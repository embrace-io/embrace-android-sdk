package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.MAX_STATE_ATTRIBUTE_KEYS
import io.embrace.android.embracesdk.internal.state.MAX_STATE_ATTRIBUTE_KEY_LENGTH
import io.embrace.android.embracesdk.internal.state.NamedStateCount
import io.embrace.android.embracesdk.internal.state.NamedStateValue
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateJournalSink
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateReplaySink
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.embrace.android.embracesdk.internal.state.StateTally
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.cutStateText
import io.embrace.android.embracesdk.internal.state.isValidStateName
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Assigns one process-wide sequence number to each change of any declared state, and keeps the current values.
 *
 * Everything that mutates goes through one lock, under which only counters are updated, the values are copied, and entries are
 * handed to queues. Reading the current values, or the values at a recent time, takes no lock.
 */
class StateRecorder(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val maxChangesInJournal: Int = MAX_CHANGES_IN_JOURNAL,
) : StateSnapshotSource {

    private val lock = Any()

    @Volatile
    private var snapshot: StateSnapshot = StateSnapshot.EMPTY

    /**
     * The most recent snapshots, each in the slot its sequence number maps to, so a reader can walk back from the newest by number
     * and notice when a slot has since been taken over.
     */
    private val window = AtomicReferenceArray<StateSnapshot?>(WINDOW_SIZE).apply { set(0, StateSnapshot.EMPTY) }

    /**
     * Receives what the journal lists so it can be relayed to an app's own log receivers. Set once, before any state is declared.
     */
    @Volatile
    var replaySink: StateReplaySink? = null

    // everything below is guarded by lock
    private var sequence = 0L
    private val declared = HashMap<String, DeclaredState>()
    private val declaredInOrder = ArrayList<DeclaredState>()
    private var journal: OpenJournal? = null
    private var stopsToCount = 0

    override fun current(): StateSnapshot = snapshot

    override fun at(timeMs: Long): StateSnapshot? {
        val newest = snapshot
        if (timeMs >= newest.recordedAtMs) {
            return newest
        }
        var number = newest.sequence - 1
        val oldest = (newest.sequence - (WINDOW_SIZE - 1)).coerceAtLeast(0)
        while (number >= oldest) {
            val candidate = window.get((number % WINDOW_SIZE).toInt())
            if (candidate == null || candidate.sequence != number) {
                // a newer snapshot has taken the slot since the newest was read, so this one is no longer kept
                return null
            }
            if (candidate.recordedAtMs <= timeMs) {
                return candidate
            }
            number--
        }
        return null
    }

    override fun numbered(sequence: Long): StateSnapshot? {
        if (sequence < 0) {
            return null
        }
        return window.get((sequence % WINDOW_SIZE).toInt())?.takeIf { it.sequence == sequence }
    }

    /**
     * Makes the state [declaration] describes one that updates are recorded for. Only the first declaration of a valid name is
     * accepted, and a refusal is counted.
     */
    fun onDeclaration(declaration: StateDeclaration) {
        val accepted = synchronized(lock) {
            if (!isValidStateName(declaration.name) || declared.containsKey(declaration.name)) {
                false
            } else {
                val state = DeclaredState(
                    declaration = declaration,
                    keys = StateKeys(declaration.name),
                    limit = declaration.maxChangesInPart.coerceAtLeast(0),
                    attributeKeys = declaration.attributeKeys.usableAttributeKeys(),
                )
                declared[declaration.name] = state
                declaredInOrder.add(state)
                true
            }
        }
        if (!accepted) {
            count(StateCounts.DECLARATION_REFUSED)
        }
    }

    /**
     * The declaration that was accepted for the state called [name], if any was.
     */
    fun standingDeclaration(name: String): StateDeclaration? = synchronized(lock) { declared[name]?.declaration }

    /**
     * Records [update] if it gives its state a value it does not already have.
     */
    fun onUpdate(update: StateUpdate) {
        var toCount: String? = null
        val stops = synchronized(lock) {
            toCount = record(update)
            takeStopsToCount()
        }
        toCount?.let(::count)
        countStops(stops)
    }

    /**
     * Applies [update] under the lock. Returns the name of what should be counted for it once the lock is released, if anything.
     */
    private fun record(update: StateUpdate): String? {
        val state = declared[update.declaration.name]
        if (state == null || state.declaration !== update.declaration) {
            return StateCounts.UNDECLARED_UPDATE
        }
        if (update.droppedChanges > 0) {
            state.reportedDrops = state.reportedDrops.plusCapped(update.droppedChanges)
        }

        val before = snapshot
        val index = before.indexOf(state.keys.name)
        val previous = if (index < 0) null else before.valueAt(index)
        if (previous != null && previous.sameAs(update.value, update.generated)) {
            // a repeat is only expected here when it is how a count of dropped changes arrives
            return if (update.droppedChanges > 0) null else StateCounts.UNEXPECTED_REPEAT
        }

        val number = ++sequence
        val value = StateValue(update.value, update.generated)
        val after = before.with(state.keys, index, value, number, clock.now())
        window.set((number % WINDOW_SIZE).toInt(), after)
        snapshot = after

        val open = journal
        if (open == null) {
            state.notInSession = state.notInSession.plusCapped(1)
            return null
        }
        if (open.sink.progress.stopped) {
            return null
        }
        state.lastSequenceInPart = number

        val ownLimitRefuses = state.listed >= state.limit
        if (ownLimitRefuses || open.listed >= maxChangesInJournal) {
            return refuse(open, state, ownLimitRefuses, number, update.timeMs)
        }

        state.listed++
        open.listed++
        val record = StateJournalRecord.Change(
            sequence = number,
            timeMs = update.timeMs,
            name = state.keys.name,
            value = value,
            attributes = if (update.droppedChanges > 0) emptyMap() else state.keep(update.attributes),
        )
        if (open.handOver(record)) {
            open.tell { onChangeListed(open.sink.progress, open.lastOrdinal, record, after, previous) }
        }
        return null
    }

    /**
     * Counts a change that a limit keeps out of [open], and marks in the journal the first time each limit does so.
     */
    private fun refuse(
        open: OpenJournal,
        state: DeclaredState,
        byOwnLimit: Boolean,
        number: Long,
        timeMs: Long,
    ): String {
        state.refused = state.refused.plusCapped(1)
        open.refused = open.refused.plusCapped(1)
        val firstRefusal = if (byOwnLimit) !state.limitReached else !open.globalLimitReached
        if (byOwnLimit) {
            state.limitReached = true
        } else {
            open.globalLimitReached = true
        }
        if (firstRefusal) {
            open.handOver(
                StateJournalRecord.LimitReached(
                    name = if (byOwnLimit) state.keys.name else null,
                    limit = if (byOwnLimit) state.limit else maxChangesInJournal,
                    sequence = number,
                    timeMs = timeMs,
                ),
            )
        }
        return if (byOwnLimit) StateCounts.STATE_LIMIT else StateCounts.GLOBAL_LIMIT
    }

    /**
     * Begins a journal on [sink] for a session part that started at [startTimeMs]. If another journal is still open it is ended
     * first, within the same step, so that no change can fall between the two.
     */
    fun openJournal(sink: StateJournalSink, startTimeMs: Long) {
        val stops = synchronized(lock) {
            journal?.let(::endOpenJournal)
            val current = snapshot
            val values = ArrayList<NamedStateValue>(current.size)
            for (i in 0 until current.size) {
                values.add(NamedStateValue(current.nameAt(i), current.valueAt(i)))
            }
            var counts: ArrayList<NamedStateCount>? = null
            for (state in declaredInOrder) {
                if (state.notInSession > 0) {
                    val list = counts ?: ArrayList<NamedStateCount>().also { counts = it }
                    list.add(NamedStateCount(state.keys.name, state.notInSession))
                    state.notInSession = 0
                }
            }
            val open = OpenJournal(sink)
            journal = open
            val opening = StateJournalRecord.Opening(
                sequence = current.sequence,
                startTimeMs = startTimeMs,
                values = values,
                notInSessionCounts = counts ?: emptyList(),
            )
            if (open.handOver(opening)) {
                open.tell { onJournalOpened(sink.progress, open.lastOrdinal, startTimeMs, current) }
            }
            takeStopsToCount()
        }
        countStops(stops)
    }

    /**
     * Ends the journal that is open, if there is one, handing it the counts of what it does not list.
     */
    fun closeJournal() {
        val stops = synchronized(lock) {
            val open = journal ?: return
            journal = null
            endOpenJournal(open)
            takeStopsToCount()
        }
        countStops(stops)
    }

    /**
     * Hands [open] its last entry, unless it has stopped, and clears what was counted for the part.
     */
    private fun endOpenJournal(open: OpenJournal) {
        var tallies: ArrayList<StateTally>? = null
        val current = snapshot
        for (state in declaredInOrder) {
            if (state.refused > 0 || state.reportedDrops > 0) {
                val lostToLimit = state.refused > 0
                val list = tallies ?: ArrayList<StateTally>().also { tallies = it }
                list.add(
                    StateTally(
                        name = state.keys.name,
                        refusedChanges = state.refused,
                        reportedDrops = state.reportedDrops,
                        limit = if (state.limitReached) state.limit else null,
                        finalValue = if (lostToLimit) current.valueOf(state.keys.name) else null,
                        finalSequence = if (lostToLimit) state.lastSequenceInPart else null,
                    ),
                )
            }
            state.resetPartCounts()
        }
        if (open.sink.progress.stopped) {
            return
        }
        val close = StateJournalRecord.Close(
            lastSequence = sequence,
            refusedChanges = open.refused,
            states = tallies ?: emptyList(),
            globalLimit = if (open.globalLimitReached) maxChangesInJournal else null,
        )
        open.handOver(close)
    }

    private fun count(name: String) {
        telemetryService.trackAppliedLimit(name, AppliedLimitType.DROP)
    }

    private fun takeStopsToCount(): Int = stopsToCount.also { stopsToCount = 0 }

    private fun countStops(stops: Int) {
        if (stops == 0) {
            return
        }
        repeat(stops) { count(StateCounts.JOURNAL_STOPPED) }
        try {
            replaySink?.onJournalStopped()
        } catch (ignored: Throwable) {
            // whatever relays the journal must never affect what is recorded
        }
    }

    private inner class OpenJournal(val sink: StateJournalSink) {
        var lastOrdinal = -1
        var listed = 0
        var refused = 0
        var globalLimitReached = false

        /**
         * Queues [record] on the journal and returns whether it was taken. Whatever the queue does, nothing is thrown from
         * here: a hand-over that fails stops the journal instead.
         */
        fun handOver(record: StateJournalRecord): Boolean {
            val ordinal = ++lastOrdinal
            return try {
                sink.append(ordinal, record)
                true
            } catch (ignored: Throwable) {
                if (sink.progress.markStopped()) {
                    stopsToCount++
                }
                false
            }
        }

        fun tell(action: StateReplaySink.() -> Unit) {
            val sink = replaySink ?: return
            try {
                sink.action()
            } catch (ignored: Throwable) {
                // whatever relays the journal must never affect what is recorded
            }
        }
    }

    private class DeclaredState(
        val declaration: StateDeclaration,
        val keys: StateKeys,
        val limit: Int,
        val attributeKeys: List<String>,
    ) {
        var notInSession = 0
        var listed = 0
        var refused = 0
        var reportedDrops = 0
        var limitReached = false
        var lastSequenceInPart = 0L

        fun resetPartCounts() {
            listed = 0
            refused = 0
            reportedDrops = 0
            limitReached = false
            lastSequenceInPart = 0L
        }

        fun keep(attributes: Map<String, String>): Map<String, String> {
            if (attributes.isEmpty() || attributeKeys.isEmpty()) {
                return emptyMap()
            }
            // a key is matched in the form it is written in, so where one is too long they are all cut before the lookup
            val anyTooLong = attributes.keys.any { it.length > MAX_STATE_ATTRIBUTE_KEY_LENGTH }
            val given = if (anyTooLong) attributes.withKeysCut() else attributes
            var kept: LinkedHashMap<String, String>? = null
            for (key in attributeKeys) {
                val value = given[key] ?: continue
                val map = kept ?: LinkedHashMap<String, String>().also { kept = it }
                map[key] = cutStateText(value)
            }
            return kept ?: emptyMap()
        }

        /**
         * These attributes with every key cut to the longest key allowed. Of keys that are the same once cut, the first stays.
         */
        private fun Map<String, String>.withKeysCut(): Map<String, String> {
            val cut = LinkedHashMap<String, String>(size)
            for ((key, value) in this) {
                val written = cutStateText(key, MAX_STATE_ATTRIBUTE_KEY_LENGTH)
                if (!cut.containsKey(written)) {
                    cut[written] = value
                }
            }
            return cut
        }
    }

    /**
     * The keys a state may put on its changes, each cut to the longest key allowed and then compared, so that a key which only
     * repeats an earlier one once cut takes no place of its own.
     */
    private fun List<String>.usableAttributeKeys(): List<String> {
        if (isEmpty()) {
            return emptyList()
        }
        val kept = ArrayList<String>(MAX_STATE_ATTRIBUTE_KEYS)
        val seen = HashSet<String>()
        for (key in this) {
            if (kept.size == MAX_STATE_ATTRIBUTE_KEYS) {
                break
            }
            val written = cutStateText(key, MAX_STATE_ATTRIBUTE_KEY_LENGTH)
            if (!StateAttributes.isReserved(written) && seen.add(written)) {
                kept.add(written)
            }
        }
        return kept
    }

    private fun Int.plusCapped(amount: Int): Int {
        val sum = toLong() + amount
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    companion object {
        /**
         * How many changes, across all states, one journal lists.
         */
        const val MAX_CHANGES_IN_JOURNAL: Int = 10_000

        /**
         * How many snapshots are kept for answering what held at a recent time.
         */
        const val WINDOW_SIZE: Int = 64
    }
}
