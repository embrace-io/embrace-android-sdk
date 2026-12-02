package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateText
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.ConcurrentHashMap

/**
 * The one place a change of a state is numbered. Under its lock it only counts, copies values and queues records: the journal's
 * writer and the replay do their work on their own workers, so a reporter never waits on a file or on an app's code. The replay
 * is built on first use, under the lock, which costs one object and no thread.
 *
 * The replay takes its own short lock while this one is held, to queue an event. Its worker holds that lock while it walks the
 * waiting events, so a reporter can wait on that walk; the walk is bounded by the replay's cap on waiting events. The counts this
 * class makes in the SDK's own telemetry are made after its lock is let go; the replay counts an event it leaves out while
 * this lock is still held.
 */
class StateRecorderImpl(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val replaySinkProvider: () -> StateReplaySink?,
    private val globalLimit: Int = GLOBAL_CHANGE_LIMIT,
) : StateRecorder {

    private val lock = Any()
    private val declarations = ConcurrentHashMap<String, StateDeclaration>()

    @Volatile
    private var current: StateSnapshot = StateSnapshot.EMPTY
    private val window = StateWindow(WINDOW_SIZE, StateSnapshot.EMPTY)

    // guarded by lock
    private val positions = HashMap<String, Int>()
    private val tallies = LinkedHashMap<String, Tally>()
    private val notInSession = LinkedHashMap<String, Int>()
    private val listedInPart = HashMap<String, Int>()
    private val ownLimitRecorded = HashSet<String>()
    private var globalListed = 0
    private var globalLimitRefused = false
    private var globalLimitRecorded = false
    private var refusedTotal = 0
    private var journal: StateJournal? = null
    private var journalStopped = false

    override fun currentSnapshot(): StateSnapshot = current

    override fun snapshotAt(timeMs: Long): StateSnapshot? {
        val snapshot = current
        if (timeMs >= snapshot.recordedAtMs) {
            return snapshot
        }
        return window.find(timeMs)
    }

    override fun declaration(name: String): StateDeclaration? = declarations[name]

    /**
     * Accepts the first valid declaration of a name. Any other is refused and counted.
     */
    fun onDeclaration(declaration: StateDeclaration) {
        val refused = synchronized(lock) {
            val existing = declarations[declaration.name]
            when {
                existing === declaration -> false
                !declaration.hasValidName || existing != null -> true
                else -> {
                    declarations[declaration.name] = declaration
                    false
                }
            }
        }
        if (refused) {
            count(StateDropCount.DECLARATION)
        }
    }

    /**
     * Records [update] if it is a change of a state whose declaration this recorder accepted.
     */
    fun onUpdate(update: StateUpdate) {
        val outcome = synchronized(lock) { record(update) }
        outcome.dropCount?.let(::count)
        if (outcome.journalStopped) {
            count(StateDropCount.JOURNAL_STOPPED)
        }
    }

    override fun switchJournal(next: StateJournal?, partStartTimeMs: Long) {
        var stopped = 0
        synchronized(lock) {
            journal?.let { closing ->
                if (!journalStopped && handOver(closing, buildClose()) == HandOverResult.STOPPED_NOW) {
                    stopped++
                }
                tallies.clear()
            }
            journal = next
            journalStopped = false
            if (next != null) {
                val snapshot = current
                val opening = StateJournalRecord.Opening(
                    seq = snapshot.seq,
                    startTimeMs = partStartTimeMs,
                    entries = snapshot.entries,
                    notInSessionCounts = LinkedHashMap(notInSession),
                )
                notInSession.clear()
                listedInPart.clear()
                ownLimitRecorded.clear()
                globalListed = 0
                globalLimitRefused = false
                globalLimitRecorded = false
                refusedTotal = 0
                when (handOver(next, opening)) {
                    HandOverResult.HANDED_OVER -> notifyReplay { it.onJournalOpened(next, opening, snapshot) }
                    HandOverResult.STOPPED_NOW -> stopped++
                    HandOverResult.REFUSED -> Unit
                }
            }
        }
        repeat(stopped) { count(StateDropCount.JOURNAL_STOPPED) }
    }

    private fun record(update: StateUpdate): Outcome {
        val name = update.declaration.name
        if (declarations[name] !== update.declaration) {
            return Outcome(StateDropCount.UNDECLARED_UPDATE)
        }
        if (update.drops > 0) {
            val tally = tallies.getOrPut(name, ::Tally)
            tally.drops = tally.drops.saturatingAdd(update.drops)
        }
        val position = positions[name]
        val previous = position?.let { current.entries[it] }
        if (previous != null && previous.value == update.value && previous.generated == update.generated) {
            return if (update.drops > 0) NO_OUTCOME else Outcome(StateDropCount.REPEAT)
        }

        val entry = StateEntry(name, update.value, update.generated)
        val snapshot = nextSnapshot(position, entry)

        val open = journal ?: run {
            notInSession[name] = (notInSession[name] ?: 0).saturatingAdd(1)
            return NO_OUTCOME
        }
        return recordInPart(open, update, snapshot, previous)
    }

    private fun recordInPart(open: StateJournal, update: StateUpdate, snapshot: StateSnapshot, previous: StateEntry?): Outcome {
        val declaration = update.declaration
        val name = declaration.name
        val tally = tallies.getOrPut(name, ::Tally)
        tally.lastSeq = snapshot.seq

        val listed = listedInPart[name] ?: 0
        if (listed >= declaration.limit) {
            tally.ownLimitRefused = true
            return refuse(tally, StateDropCount.CHANGE_LIMIT, open, ownLimitRecorded.add(name)) {
                StateJournalRecord.Limit(name, declaration.limit, snapshot.seq, update.timeMs)
            }
        }
        if (globalListed >= globalLimit) {
            globalLimitRefused = true
            val first = !globalLimitRecorded
            globalLimitRecorded = true
            return refuse(tally, StateDropCount.GLOBAL_CHANGE_LIMIT, open, first) {
                StateJournalRecord.Limit(null, globalLimit, snapshot.seq, update.timeMs)
            }
        }
        listedInPart[name] = listed + 1
        globalListed++

        val change = StateJournalRecord.Change(
            seq = snapshot.seq,
            timeMs = update.timeMs,
            name = name,
            value = update.value,
            generated = update.generated,
            attributes = declaredAttributes(declaration, update.attributes),
        )
        return handOverChange(open, change, snapshot, previous)
    }

    private fun handOverChange(
        open: StateJournal,
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateEntry?,
    ): Outcome {
        if (journalStopped) {
            return NO_OUTCOME
        }
        return when (handOver(open, change)) {
            HandOverResult.HANDED_OVER -> {
                notifyReplay { it.onChange(open, change, snapshot, previous) }
                NO_OUTCOME
            }
            HandOverResult.STOPPED_NOW -> Outcome(journalStopped = true)
            HandOverResult.REFUSED -> NO_OUTCOME
        }
    }

    private inline fun refuse(
        tally: Tally,
        dropCount: StateDropCount,
        open: StateJournal,
        firstRefusal: Boolean,
        limitRecord: () -> StateJournalRecord.Limit,
    ): Outcome {
        tally.refused = tally.refused.saturatingAdd(1)
        refusedTotal = refusedTotal.saturatingAdd(1)
        val stoppedNow = firstRefusal && !journalStopped && handOver(open, limitRecord()) == HandOverResult.STOPPED_NOW
        return Outcome(dropCount, stoppedNow)
    }

    private fun nextSnapshot(position: Int?, entry: StateEntry): StateSnapshot {
        val previous = current
        val entries = ArrayList<StateEntry>(previous.entries.size + 1)
        entries.addAll(previous.entries)
        if (position == null) {
            positions[entry.name] = entries.size
            entries.add(entry)
        } else {
            entries[position] = entry
        }
        // the SDK's clock never runs backwards, but the window's search relies on it, so it is kept in order regardless
        val recordedAtMs = maxOf(clock.now(), previous.recordedAtMs)
        val snapshot = StateSnapshot(previous.seq + 1, entries, recordedAtMs)
        current = snapshot
        window.add(snapshot)
        return snapshot
    }

    private fun declaredAttributes(declaration: StateDeclaration, attributes: Map<String, String>): Map<String, String> {
        if (attributes.isEmpty() || declaration.keys.isEmpty()) {
            return emptyMap()
        }
        val kept = LinkedHashMap<String, String>()
        attributes.forEach { (key, value) ->
            val cutKey = StateText.cutKey(key)
            if (cutKey in declaration.keys && !kept.containsKey(cutKey)) {
                kept[cutKey] = StateText.cutValue(value)
            }
        }
        return kept
    }

    private fun buildClose(): StateJournalRecord.Close {
        val snapshot = current
        val states = tallies.mapNotNull { (name, tally) ->
            if (tally.refused == 0 && tally.drops == 0) {
                return@mapNotNull null
            }
            val hadRefusal = tally.refused > 0
            StateJournalRecord.ClosedState(
                name = name,
                refused = tally.refused,
                drops = tally.drops,
                ownLimit = if (tally.ownLimitRefused) declarations[name]?.limit else null,
                finalValue = if (hadRefusal) positions[name]?.let { snapshot.entries[it] } else null,
                finalSeq = if (hadRefusal) tally.lastSeq else null,
            )
        }
        return StateJournalRecord.Close(
            lastSeq = snapshot.seq,
            refusedTotal = refusedTotal,
            states = states,
            globalLimit = if (globalLimitRefused) globalLimit else null,
        )
    }

    /**
     * Hands [record] to [target], treating anything thrown as a hand-over that failed, so nothing a writer does reaches a reporter.
     */
    private fun handOver(target: StateJournal, record: StateJournalRecord): HandOverResult {
        val result = try {
            target.handOver(record)
        } catch (ignored: Throwable) {
            HandOverResult.STOPPED_NOW
        }
        if (result != HandOverResult.HANDED_OVER) {
            journalStopped = true
        }
        return result
    }

    private inline fun notifyReplay(action: (StateReplaySink) -> Unit) {
        try {
            replaySinkProvider()?.let(action)
        } catch (ignored: Throwable) {
            // the replay only queues; a failure there must not reach a reporter
        }
    }

    private fun count(dropCount: StateDropCount) {
        telemetryService.trackAppliedLimit(dropCount.telemetryName, AppliedLimitType.DROP)
    }

    private fun Int.saturatingAdd(amount: Int): Int {
        val sum = toLong() + amount
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    /**
     * What one state did in the part that is open, or since the last journal closed for its drops.
     */
    private class Tally {
        var refused: Int = 0
        var drops: Int = 0
        var lastSeq: Long = 0
        var ownLimitRefused: Boolean = false
    }

    /**
     * What to count after the lock is released.
     */
    private class Outcome(
        val dropCount: StateDropCount? = null,
        val journalStopped: Boolean = false,
    )

    companion object {
        const val WINDOW_SIZE: Int = 64
        const val GLOBAL_CHANGE_LIMIT: Int = 10_000
        private val NO_OUTCOME = Outcome()
    }
}
