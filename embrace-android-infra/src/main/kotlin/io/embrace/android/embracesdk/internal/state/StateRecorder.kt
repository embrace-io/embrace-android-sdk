package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus

/**
 * Numbers state changes and holds the latest value of each declared state.
 *
 * [onUpdate] runs on the caller's thread. Its critical section is short and does no I/O: it bumps counters, swaps in a new
 * [StateSnapshot] and enqueues. [current] and [snapshotAt] are lock-free.
 */
class StateRecorder(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val globalChangeLimit: Int = GLOBAL_CHANGE_LIMIT,
    windowSize: Int = WINDOW_SIZE,
) {

    private val lock = Any()
    private val states = HashMap<String, RegisteredState>()
    private val window = SnapshotWindow(windowSize)

    @Volatile
    private var currentSnapshot: StateSnapshot = StateSnapshot.EMPTY

    private var sequence = 0L
    private var journal: StateJournal? = null
    private var journalStopped = false
    private var refusedInPart = 0
    private var listedInPart = 0
    private var globalLimitHit = false

    /**
     * Receives what the journal lists. Set before any state is declared, and never changed afterwards.
     */
    @Volatile
    var replay: StateReplay? = null

    /**
     * Starts listening for declarations and updates on [eventBus].
     */
    fun register(eventBus: EventBus) {
        eventBus.addHandler(StateChannels.DECLARATION, ::onDeclaration)
        eventBus.addHandler(StateChannels.UPDATE, ::onUpdate)
    }

    /**
     * Every state's value now.
     */
    fun current(): StateSnapshot = currentSnapshot

    /**
     * The values that held at [timeMs] by the SDK's clock, or null if that is further back than the history kept.
     */
    fun snapshotAt(timeMs: Long): StateSnapshot? {
        val now = currentSnapshot
        return if (timeMs >= now.recordedAtMs) now else window.find(timeMs)
    }

    fun onDeclaration(declaration: StateDeclaration) {
        val accepted = synchronized(lock) {
            if (!isValidStateName(declaration.name) || states.containsKey(declaration.name)) {
                false
            } else {
                states[declaration.name] = RegisteredState(declaration)
                true
            }
        }
        if (!accepted) {
            count(StateCounts.DECLARATION_REFUSED)
        }
    }

    fun onUpdate(update: StateUpdate) {
        var outcome = 0
        var target: StateJournal? = null
        synchronized(lock) {
            outcome = record(update)
            target = journal
        }
        if (outcome and UNDECLARED != 0) {
            count(StateCounts.UNDECLARED_UPDATE)
        }
        if (outcome and REPEATED != 0) {
            count(StateCounts.REPEAT)
        }
        if (outcome and STATE_LIMITED != 0) {
            count(StateCounts.STATE_LIMIT)
        }
        if (outcome and GLOBALLY_LIMITED != 0) {
            count(StateCounts.GLOBAL_LIMIT)
        }
        if (outcome and STOPPED != 0) {
            countStop(target)
        }
        if (outcome and EVENT_LEFT_OUT != 0) {
            count(StateCounts.EVENT_LEFT_OUT)
        }
    }

    /**
     * Passes a value from a hosted layer to the data source that declared [name], if it takes such values.
     */
    fun reportHosted(name: String, value: String, timestampMs: Long) {
        val handler = synchronized(lock) { states[name]?.declaration?.hostedReports }
        if (handler == null) {
            count(StateCounts.UNDECLARED_UPDATE)
        } else {
            handler.onHostedReport(value, timestampMs)
        }
    }

    /**
     * Switches journaling to [next]. Closing the current journal and opening [next] happen in one critical section.
     */
    fun beginJournal(next: StateJournal, partStartMs: Long) {
        var unclosed: StateJournal? = null
        val unopened = synchronized(lock) {
            unclosed = closeJournal()
            val snapshot = currentSnapshot
            var counts: ArrayList<StateCount>? = null
            for (state in states.values) {
                if (state.notInSession > 0) {
                    counts = (counts ?: ArrayList()).also { it.add(StateCount(state.name, state.notInSession)) }
                    state.notInSession = 0
                }
            }
            journal = next
            journalStopped = false
            val open = StateJournalRecord.Open(partStartMs, snapshot, counts ?: emptyList())
            val handed = handOver(next, open)
            if (handed || open.isWritten) {
                replay?.onPartOpened(open)
            }
            !handed
        }
        countStop(unclosed)
        if (unopened) {
            countStop(next)
        }
    }

    /**
     * Ends the journal in progress, if any, handing it what the part closes with.
     */
    fun endJournal() {
        val unclosed = synchronized(lock) {
            closeJournal()
        }
        countStop(unclosed)
    }

    /**
     * Called by a journal's writer when it stops writing before everything it was handed is in the file. That can be learned
     * long after the recorder has moved on from [stopped], since records are written later than they are handed over.
     */
    fun onJournalStopped(stopped: StateJournal) {
        synchronized(lock) {
            if (journal === stopped) {
                journalStopped = true
            }
        }
        countStop(stopped)
    }

    private fun record(update: StateUpdate): Int {
        val state = states[update.declaration.name]
        if (state == null || state.declaration !== update.declaration) {
            return UNDECLARED
        }
        if (update.droppedCount > 0) {
            state.reportedDrops = saturatedSum(state.reportedDrops, update.droppedCount)
        }

        val before = currentSnapshot
        val previous = if (state.index >= 0) before.valueAt(state.index) else null
        if (previous != null && previous == update.value) {
            return if (update.droppedCount > 0) 0 else REPEATED
        }

        val number = ++sequence
        val after = before.with(state.index, state.name, update.value, number, clock.now())
        if (state.index < 0) {
            state.index = after.size - 1
        }
        currentSnapshot = after
        window.add(after)

        val target = journal
        if (target == null) {
            state.notInSession = saturatedSum(state.notInSession, 1)
            return 0
        }
        if (journalStopped) {
            return 0
        }
        state.lastSequenceInPart = number
        return list(target, state, update, number, after, previous)
    }

    /**
     * Applies both limits to a change made while a journal is open, and lists it if neither keeps it out.
     */
    private fun list(
        target: StateJournal,
        state: RegisteredState,
        update: StateUpdate,
        number: Long,
        after: StateSnapshot,
        previous: StateValue?,
    ): Int {
        if (state.listedInPart >= state.limit) {
            state.refusedInPart = saturatedSum(state.refusedInPart, 1)
            refusedInPart = saturatedSum(refusedInPart, 1)
            if (!state.limitHit) {
                state.limitHit = true
                val limit = StateJournalRecord.LimitReached(state.name, state.limit, number, update.timestampMs)
                if (!handOver(target, limit)) {
                    return STATE_LIMITED or STOPPED
                }
            }
            return STATE_LIMITED
        }
        if (listedInPart >= globalChangeLimit) {
            state.refusedInPart = saturatedSum(state.refusedInPart, 1)
            refusedInPart = saturatedSum(refusedInPart, 1)
            if (!globalLimitHit) {
                globalLimitHit = true
                val limit = StateJournalRecord.LimitReached(null, globalChangeLimit, number, update.timestampMs)
                if (!handOver(target, limit)) {
                    return GLOBALLY_LIMITED or STOPPED
                }
            }
            return GLOBALLY_LIMITED
        }
        state.listedInPart++
        listedInPart++

        val change = StateJournalRecord.Change(
            sequence = number,
            timestampMs = update.timestampMs,
            name = state.name,
            value = update.value,
            attributes = state.keep(update.attributes),
        )
        val handed = handOver(target, change)
        if (!handed && !change.isWritten) {
            return STOPPED
        }

        // a failed hand-over can follow a write. The record is then settled as written, and the replay is told as usual
        val replayed = replay?.onChange(change, after, previous) ?: true
        return (if (handed) 0 else STOPPED) or (if (replayed) 0 else EVENT_LEFT_OUT)
    }

    /**
     * Ends the journal in progress and returns it if its closing record could not be handed over, which is a stop to count.
     */
    private fun closeJournal(): StateJournal? {
        val closing = journal ?: return null
        val unclosed = !journalStopped && !handOver(closing, closingRecord())
        for (state in states.values) {
            state.resetPartTally()
        }
        refusedInPart = 0
        listedInPart = 0
        globalLimitHit = false
        journal = null
        journalStopped = false
        return closing.takeIf { unclosed }
    }

    private fun closingRecord(): StateJournalRecord.Close {
        var entries: ArrayList<StateCloseEntry>? = null
        val snapshot = currentSnapshot
        for (state in states.values) {
            if (state.refusedInPart > 0 || state.reportedDrops > 0) {
                entries = (entries ?: ArrayList()).also { it.add(state.closeEntry(snapshot)) }
            }
        }
        return StateJournalRecord.Close(
            lastSequence = sequence,
            refusedChanges = refusedInPart,
            globalLimit = if (globalLimitHit) globalChangeLimit else null,
            states = entries ?: emptyList(),
        )
    }

    /**
     * Offers [record] to [target]. A false return or an exception marks the journal stopped; nothing is rethrown.
     */
    private fun handOver(target: StateJournal, record: StateJournalRecord): Boolean {
        val taken = try {
            target.offer(record)
        } catch (_: Throwable) {
            false
        }
        if (!taken) {
            journalStopped = true
        }
        return taken
    }

    /**
     * Counts that [stopped] stopped, unless that was counted already.
     */
    private fun countStop(stopped: StateJournal?) {
        val first = try {
            stopped?.claimStop() == true
        } catch (_: Throwable) {
            false
        }
        if (first) {
            count(StateCounts.JOURNAL_STOPPED)
        }
    }

    private fun count(name: String) {
        try {
            telemetryService.trackAppliedLimit(name, AppliedLimitType.DROP)
        } catch (_: Throwable) {
            // a count must never reach whoever reported the state
        }
    }

    private class RegisteredState(val declaration: StateDeclaration) {
        val name: String = declaration.name
        val limit: Int = declaration.changeLimit.coerceAtLeast(0)
        val keys: List<String> = keptKeys(declaration.attributeKeys)

        var index = -1
        var notInSession = 0
        var listedInPart = 0
        var refusedInPart = 0
        var reportedDrops = 0
        var lastSequenceInPart = 0L
        var limitHit = false

        fun closeEntry(snapshot: StateSnapshot): StateCloseEntry {
            val refused = refusedInPart > 0
            return StateCloseEntry(
                name = name,
                refusedChanges = refusedInPart,
                reportedDrops = reportedDrops,
                limit = if (limitHit) limit else null,
                finalValue = if (refused && index >= 0) snapshot.valueAt(index) else null,
                finalSequence = if (refused) lastSequenceInPart else null,
            )
        }

        fun resetPartTally() {
            listedInPart = 0
            refusedInPart = 0
            reportedDrops = 0
            lastSequenceInPart = 0L
            limitHit = false
        }

        /**
         * The attributes of a change that are under declared keys, each key and value shortened to its limit.
         */
        fun keep(attributes: Map<String, String>): List<StateAttribute> {
            if (attributes.isEmpty() || keys.isEmpty()) {
                return emptyList()
            }
            val kept = ArrayList<StateAttribute>(minOf(attributes.size, keys.size))
            for ((key, value) in attributes) {
                val limited = limitStateAttributeKey(key)
                if (limited in keys && kept.none { it.key == limited }) {
                    kept.add(StateAttribute(limited, limitStateValue(value)))
                }
            }
            return kept
        }
    }

    companion object {
        const val GLOBAL_CHANGE_LIMIT: Int = 10_000
        const val WINDOW_SIZE: Int = 64

        private const val UNDECLARED = 1
        private const val REPEATED = 2
        private const val STATE_LIMITED = 4
        private const val GLOBALLY_LIMITED = 8
        private const val STOPPED = 16
        private const val EVENT_LEFT_OUT = 32

        private const val MAX_NAME_LENGTH = 100

        /**
         * Whether [name] can name a state.
         */
        fun isValidStateName(name: String): Boolean =
            name.length in 1..MAX_NAME_LENGTH && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

        private fun keptKeys(declared: List<String>): List<String> {
            val kept = ArrayList<String>(minOf(declared.size, STATE_MAX_ATTRIBUTE_KEYS))
            for (key in declared) {
                val limited = limitStateAttributeKey(key)
                if (!StateKeys.isRefusedAttributeKey(limited) && limited !in kept) {
                    kept.add(limited)
                    if (kept.size == STATE_MAX_ATTRIBUTE_KEYS) {
                        break
                    }
                }
            }
            return kept
        }

        private fun saturatedSum(a: Int, b: Int): Int {
            val sum = a.toLong() + b.toLong()
            return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
        }
    }
}
