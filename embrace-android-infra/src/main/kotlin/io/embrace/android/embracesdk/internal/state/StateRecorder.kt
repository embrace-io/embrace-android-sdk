package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.journal.StateCloseEntry
import io.embrace.android.embracesdk.internal.state.journal.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.plusSaturated

/**
 * Numbers state changes and holds the latest value of each declared state.
 *
 * [onUpdate] runs on the caller's thread. Its critical section does no I/O: it bumps counters, swaps in a new [StateSnapshot]
 * and offers records to the journal and the replay, which must not block. Making those calls under the one lock is what keeps
 * sequence numbers gap-free in journal order and the replay in sequence order. Counts are tracked after the lock is released.
 * [current] and [snapshotAt] are lock-free.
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
     * Receives what the journal lists. Set before any state is declared and never changed afterwards, so a volatile is enough.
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
            trackCount(StateCounts.DECLARATION_REFUSED)
        }
    }

    fun onUpdate(update: StateUpdate) {
        var outcome = UpdateOutcome.NONE
        var target: StateJournal? = null
        synchronized(lock) {
            outcome = record(update)
            target = journal
        }
        val countName = outcome.countName
        if (countName != null) {
            trackCount(countName)
        }
        if (outcome.stopped) {
            countStop(target)
        }
        if (outcome.eventLeftOut) {
            trackCount(StateCounts.EVENT_LEFT_OUT)
        }
    }

    /**
     * Passes a value from a hosted layer to the data source that declared [name], if it takes such values.
     */
    fun reportHosted(name: String, value: String, timestampMs: Long) {
        val handler = synchronized(lock) { states[name]?.declaration?.hostedReports }
        if (handler == null) {
            trackCount(StateCounts.UNDECLARED_UPDATE)
        } else {
            handler.onHostedReport(value, timestampMs)
        }
    }

    fun beginJournal(next: StateJournal, partStartMs: Long) {
        var unclosed: StateJournal? = null

        // one critical section so no change falls between the two journals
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
            val handed = offerRecord(next, open)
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

    fun endJournal() {
        val unclosed = synchronized(lock) {
            closeJournal()
        }
        countStop(unclosed)
    }

    /**
     * Called by a journal's writer when it stops writing before everything it was handed is in the file. The recorder may have
     * moved on to another journal by then, hence the identity check.
     */
    fun onJournalStopped(stopped: StateJournal) {
        synchronized(lock) {
            if (journal === stopped) {
                journalStopped = true
            }
        }
        countStop(stopped)
    }

    private fun record(update: StateUpdate): UpdateOutcome {
        val state = states[update.declaration.name]
        if (state == null || state.declaration !== update.declaration) {
            return UpdateOutcome.UNDECLARED
        }
        if (update.droppedCount > 0) {
            state.reportedDrops = state.reportedDrops.plusSaturated(update.droppedCount)
        }

        val before = currentSnapshot
        val previous = if (state.index >= 0) before.valueAt(state.index) else null
        if (previous != null && previous == update.value) {
            return if (update.droppedCount > 0) UpdateOutcome.NONE else UpdateOutcome.REPEATED
        }

        val number = ++sequence
        val after = if (state.index >= 0) {
            before.withValueAt(state.index, update.value, number, clock.now())
        } else {
            before.withAppendedValue(state.name, update.value, number, clock.now())
        }
        if (state.index < 0) {
            state.index = after.size - 1
        }
        currentSnapshot = after
        window.add(after)

        val target = journal
        if (target == null) {
            state.notInSession = state.notInSession.plusSaturated(1)
            return UpdateOutcome.NONE
        }
        if (journalStopped) {
            return UpdateOutcome.NONE
        }
        state.lastSequenceInPart = number
        return listChange(target, state, update, number, after, previous)
    }

    private fun listChange(
        target: StateJournal,
        state: RegisteredState,
        update: StateUpdate,
        number: Long,
        after: StateSnapshot,
        previous: StateValue?,
    ): UpdateOutcome {
        if (state.listedInPart >= state.limit) {
            countRefusal(state)
            if (!state.limitHit) {
                state.limitHit = true
                val limit = StateJournalRecord.LimitReached(state.name, state.limit, number, update.timestampMs)
                if (!offerRecord(target, limit)) {
                    return UpdateOutcome.STATE_LIMITED_AND_STOPPED
                }
            }
            return UpdateOutcome.STATE_LIMITED
        }
        if (listedInPart >= globalChangeLimit) {
            countRefusal(state)
            if (!globalLimitHit) {
                globalLimitHit = true
                val limit = StateJournalRecord.LimitReached(null, globalChangeLimit, number, update.timestampMs)
                if (!offerRecord(target, limit)) {
                    return UpdateOutcome.GLOBALLY_LIMITED_AND_STOPPED
                }
            }
            return UpdateOutcome.GLOBALLY_LIMITED
        }
        state.listedInPart++
        listedInPart++

        val change = StateJournalRecord.Change(
            sequence = number,
            timestampMs = update.timestampMs,
            name = state.name,
            value = update.value,
            attributes = state.filterAttributes(update.attributes),
        )
        val handed = offerRecord(target, change)
        if (!handed && !change.isWritten) {
            return UpdateOutcome.STOPPED
        }

        // a failed hand-over can follow a write. The record is then settled as written, and the replay is told as usual
        val replayed = replay?.onChange(change, after, previous) ?: true
        return UpdateOutcome.listed(stopped = !handed, eventLeftOut = !replayed)
    }

    // returns the journal whose closing record was refused, so the caller counts the stop outside the lock
    private fun closeJournal(): StateJournal? {
        val closing = journal ?: return null
        val unclosed = !journalStopped && !offerRecord(closing, closingRecord())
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

    private fun offerRecord(target: StateJournal, record: StateJournalRecord): Boolean {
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

    private fun countStop(stopped: StateJournal?) {
        val first = try {
            stopped?.claimStop() == true
        } catch (_: Throwable) {
            false
        }
        if (first) {
            trackCount(StateCounts.JOURNAL_STOPPED)
        }
    }

    private fun trackCount(name: String) {
        try {
            telemetryService.trackAppliedLimit(name, AppliedLimitType.DROP)
        } catch (_: Throwable) {
            // a count must never reach whoever reported the state
        }
    }

    private fun countRefusal(state: RegisteredState) {
        state.refusedInPart = state.refusedInPart.plusSaturated(1)
        refusedInPart = refusedInPart.plusSaturated(1)
    }

    companion object {
        const val GLOBAL_CHANGE_LIMIT: Int = 10_000
        const val WINDOW_SIZE: Int = 64

        private const val MAX_NAME_LENGTH = 100

        private fun isValidStateName(name: String): Boolean =
            name.length in 1..MAX_NAME_LENGTH && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }
}
