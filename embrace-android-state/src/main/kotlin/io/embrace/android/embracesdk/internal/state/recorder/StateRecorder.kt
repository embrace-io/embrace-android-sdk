package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateCountEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.model.HostedStateReceiver
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.replay.PendingStateEvent
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshots
import io.embrace.android.embracesdk.internal.state.snapshot.StateWindow
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.PropertyUtils
import io.embrace.android.embracesdk.internal.utils.event.EventBus

/**
 * Puts the changes of all states into a single order, keeps each state's current value, and decides what a session
 * part's journal lists.
 *
 * Everything that orders or counts happens under one lock, and the critical section is limited to counters, a snapshot
 * copy and queue offers: a reporter is often the main thread, so nothing here may wait for a file or run
 * code of the app's. Reading the values takes no lock at all.
 *
 * @param processIdentifier fetched ahead of locking, since a different component of the SDK may supply it
 * @param replay told of each listed change and of each part that opens with values, or null if nothing receives them
 */
class StateRecorder(
    private val clock: Clock,
    private val processIdentifier: () -> String,
    private val telemetry: InternalTelemetryService,
    private val replay: StateReplay?,
    private val globalChangeLimit: Int,
) : StateSnapshots {

    private val lock = Any()
    private val window = StateWindow()

    // replaced rather than changed, so that a hosted report can look a state up with no lock
    @Volatile
    private var declared: Map<String, DeclaredState> = emptyMap()

    private var sequence = 0L
    private var journal: StateJournal? = null

    /**
     * Whether a session part is running. With no [journal], that is a part whose journal stopped or never started.
     */
    private var partRunning = false
    private var listedInPart = 0
    private var refusedInPart = 0
    private var globalLimitRefused = false

    /**
     * Registers the recorder for declarations and updates. It has to run ahead of every data source's first capture.
     */
    fun listenOn(eventBus: EventBus) {
        eventBus.addHandler(StateDeclaration.KEY, ::onDeclaration)
        eventBus.addHandler(StateUpdate.KEY, ::onUpdate)
    }

    override fun current(): StateSnapshot = window.current()

    override fun at(timeMs: Long): StateSnapshot? = window.at(timeMs)

    /**
     * Where a hosted SDK's report for [name] goes, or null if no state of that name is declared or it takes none.
     */
    fun hostedReceiver(name: String): HostedStateReceiver? = declared[name]?.declaration?.hostedReports

    fun onDeclaration(declaration: StateDeclaration) {
        val accepted = synchronized(lock) {
            if (declaration.hasValidName && !declared.containsKey(declaration.name)) {
                declared = declared + (declaration.name to DeclaredState(declaration))
                true
            } else {
                false
            }
        }
        if (!accepted) {
            StateCount.DECLARATION.track(telemetry)
        }
    }

    fun onUpdate(update: StateUpdate) {
        val outcome = UpdateOutcome()
        synchronized(lock) {
            // read before anything is changed: a clock that throws must leave no number spent and no value replaced
            val nowMs = clock.now()
            record(update, nowMs, outcome)
        }
        outcome.finish(telemetry)
    }

    /**
     * Ends the journal of the part that was running, if any, and begins [next] for the part that starts, in one step,
     * so that two consecutive parts leave no gap for a change to fall into.
     *
     * A failure leaves every journal it kept from its due as stopped, counts each, and is then thrown to the caller.
     *
     * @param next the starting part's journal, or null if no part follows
     * @param partStartMs when the part that starts began
     */
    fun changeJournal(next: StateJournal?, partStartMs: Long) {
        val outcome = UpdateOutcome()
        var openingProcess: String? = null
        if (next != null) {
            try {
                openingProcess = processIdentifier()
            } catch (failure: Throwable) {
                outcome.failure = failure
            }
        }
        synchronized(lock) {
            val ending = currentJournal()
            if (ending != null && !(outcome.failure == null && endJournal(ending, outcome))) {
                outcome.stoppedJournals++
            }
            journal = null
            if (partRunning) {
                // only a part that ran takes its tallies with it: drops reported with no part running stay for the
                // close of the next journal
                for (state in declared.values) {
                    state.resetPartTallies()
                }
                listedInPart = 0
                refusedInPart = 0
                globalLimitRefused = false
            }
            partRunning = false

            if (next != null) {
                partRunning = true
                // a failure while the last journal was ending keeps the next one from starting too
                val begun = outcome.failure == null && openingProcess != null &&
                    beginJournal(next, openingProcess, partStartMs, outcome)
                if (begun) {
                    journal = next
                } else {
                    // a journal that never starts still uses up the counts it would have opened with
                    for (state in declared.values) {
                        state.changesWithNoPart = 0
                    }
                    outcome.stoppedJournals++
                }
            }
        }
        outcome.finish(telemetry)
    }

    private fun record(update: StateUpdate, nowMs: Long, outcome: UpdateOutcome) {
        val state = declared[update.declaration.name]
        if (state == null || state.declaration !== update.declaration) {
            outcome.count = StateCount.UNDECLARED_UPDATE
            return
        }
        state.reportedDrops = saturatingAdd(state.reportedDrops, update.reportedDrops)

        val before = window.current()
        val previous = if (state.index == DeclaredState.NO_VALUE) null else before.valueAt(state.index)
        if (previous == update.value) {
            // an unchanged value is legitimate only as a carrier for reportedDrops
            if (update.reportedDrops == 0) {
                outcome.count = StateCount.REPEAT
            }
            return
        }

        sequence++
        if (state.index == DeclaredState.NO_VALUE) {
            state.index = before.size
        }
        val snapshot = before.with(state.index, state.keys, update.value, sequence, nowMs)
        window.publish(snapshot)

        val open = currentJournal()
        if (open != null) {
            journalChange(open, state, update, snapshot, previous, outcome)
        } else if (!partRunning) {
            state.changesWithNoPart = saturatingAdd(state.changesWithNoPart, 1)
        }
    }

    /**
     * Lists the change in [open], or counts it as kept out by a limit. The value is already replaced either way, so
     * every reader goes on seeing the true value past a limit.
     */
    private fun journalChange(
        open: StateJournal,
        state: DeclaredState,
        update: StateUpdate,
        snapshot: StateSnapshot,
        previous: StateValue?,
        outcome: UpdateOutcome,
    ) {
        state.lastSequenceInPart = sequence
        val ownLimitReached = state.listedChanges >= state.declaration.changeLimit
        if (ownLimitReached || listedInPart >= globalChangeLimit) {
            refuse(state, update, open, ownLimit = ownLimitReached, outcome)
            return
        }
        state.listedChanges++
        listedInPart++

        val record = StateJournalRecord.Change(
            sequence = sequence,
            timestampMs = update.timestampMs,
            name = state.declaration.name,
            value = update.value,
            attributes = declaredAttributes(state.declaration, update.attributes),
        )
        val event = if (replay != null) PendingStateEvent.Change(record, snapshot, previous) else null
        if (!open.append(record, event)) {
            // the record was not taken, so its event is already settled as dropped: skip the replay
            stopJournal(outcome)
        } else if (event != null) {
            tellReplay(event, outcome)
        }
    }

    /**
     * The journal that takes records now, or null with none open or once the open one has stopped.
     */
    private fun currentJournal(): StateJournal? {
        val open = journal ?: return null
        if (open.stopped) {
            // the journal's own writer stopped it, and counted the stop then
            journal = null
            return null
        }
        return open
    }

    private fun refuse(state: DeclaredState, update: StateUpdate, open: StateJournal, ownLimit: Boolean, outcome: UpdateOutcome) {
        val isFirstRefusal = if (ownLimit) !state.ownLimitRefused else !globalLimitRefused
        state.refusedChanges = saturatingAdd(state.refusedChanges, 1)
        refusedInPart = saturatingAdd(refusedInPart, 1)
        if (ownLimit) {
            state.ownLimitRefused = true
            outcome.count = StateCount.CHANGE_LIMIT
        } else {
            globalLimitRefused = true
            outcome.count = StateCount.GLOBAL_CHANGE_LIMIT
        }
        if (isFirstRefusal) {
            val limit = StateJournalRecord.Limit(
                name = if (ownLimit) state.declaration.name else null,
                limit = if (ownLimit) state.declaration.changeLimit else globalChangeLimit,
                sequence = sequence,
                timestampMs = update.timestampMs,
            )
            if (!open.append(limit, null)) {
                stopJournal(outcome)
            }
        }
    }

    private fun tellReplay(event: PendingStateEvent.Change, outcome: UpdateOutcome) {
        try {
            if (replay?.onChange(event) == false) {
                outcome.count = StateCount.CHANGE_EVENT
            }
        } catch (failure: Throwable) {
            // the change is kept, since its record is already queued for the journal. Only its event is lost
            outcome.count = StateCount.CHANGE_EVENT
            outcome.failure = failure
        }
    }

    private fun stopJournal(outcome: UpdateOutcome) {
        journal = null
        outcome.stoppedJournals++
    }

    /**
     * Hands [open] what its part closes with.
     *
     * @return whether the hand-over of the close succeeded
     */
    private fun endJournal(open: StateJournal, outcome: UpdateOutcome): Boolean {
        return try {
            val states = declared.values
            val current = window.current()
            val tallies = states
                .filter { it.refusedChanges > 0 || it.reportedDrops > 0 }
                .map { state ->
                    val refused = state.refusedChanges > 0
                    StateTally(
                        name = state.declaration.name,
                        refusedChanges = state.refusedChanges,
                        reportedDrops = state.reportedDrops,
                        ownLimit = if (state.ownLimitRefused) state.declaration.changeLimit else null,
                        finalValue = if (refused) current.valueAt(state.index) else null,
                        finalSequence = if (refused) state.lastSequenceInPart else null,
                    )
                }
            val close = StateJournalRecord.Close(
                lastSequence = sequence,
                refusedChanges = refusedInPart,
                globalLimit = if (globalLimitRefused) globalChangeLimit else null,
                tallies = tallies,
            )
            open.append(close, null)
        } catch (failure: Throwable) {
            outcome.failure = failure
            false
        }
    }

    /**
     * Hands [next] what its part opens with, and tells the replay of the part's start.
     *
     * @return whether the journal is open and taking records
     */
    private fun beginJournal(next: StateJournal, process: String, partStartMs: Long, outcome: UpdateOutcome): Boolean {
        return try {
            val snapshot = window.current()
            val states = declared.values
            val counts = states
                .filter { it.changesWithNoPart > 0 }
                .map { StateCountEntry(it.declaration.name, it.changesWithNoPart) }
            // consumed by this journal only; never re-queued for a later one
            for (state in states) {
                state.changesWithNoPart = 0
            }
            val opening = StateJournalRecord.Opening(process, snapshot, partStartMs, counts)
            val event = if (replay != null && !snapshot.isEmpty()) PendingStateEvent.PartStart(partStartMs, snapshot) else null
            if (!next.append(opening, event)) {
                return false
            }
            if (event != null) {
                replay?.onPartStart(event)
            }
            true
        } catch (failure: Throwable) {
            outcome.failure = failure
            false
        }
    }

    private fun declaredAttributes(declaration: StateDeclaration, supplied: Map<String, String>): Map<String, String> {
        if (supplied.isEmpty() || declaration.attributeKeys.isEmpty()) {
            return emptyMap()
        }
        val kept = LinkedHashMap<String, String>(declaration.attributeKeys.size)
        for ((key, value) in supplied) {
            val cutKey = StateDeclaration.cutAttributeKey(key)
            if (cutKey in declaration.attributeKeys && !kept.containsKey(cutKey)) {
                kept[cutKey] = PropertyUtils.truncate(value, StateValue.MAX_LENGTH)
            }
        }
        return kept
    }

    private fun saturatingAdd(count: Int, added: Int): Int {
        val sum = count.toLong() + added.coerceAtLeast(0)
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    /**
     * What an update or a change of part leaves to do after the lock is released: nothing is counted and nothing is
     * thrown while it is held.
     */
    private class UpdateOutcome {
        var count: StateCount? = null
        var stoppedJournals: Int = 0
        var failure: Throwable? = null

        fun finish(telemetry: InternalTelemetryService) {
            count?.track(telemetry)
            repeat(stoppedJournals) {
                StateCount.JOURNAL_STOPPED.track(telemetry)
            }
            failure?.let { throw it }
        }
    }

    companion object {

        /**
         * Cap on the changes one journal lists, summed across states. A backstop beside each
         * state's own limit, that ordinary use stays far below.
         */
        const val GLOBAL_CHANGE_LIMIT: Int = 10_000
    }
}
