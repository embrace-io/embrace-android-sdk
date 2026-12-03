package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.journal.StateChangeCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.PropertyUtils
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import java.util.concurrent.ConcurrentHashMap

/**
 * Single writer of state: assigns a process-wide sequence number to each accepted change and publishes an immutable
 * snapshot of all values.
 *
 * A change is applied to the snapshot first and routed afterward: into the open journal, subject to the per-state and
 * global limits, or into a per-state counter when no journal is open.
 *
 * All reporters serialize on one lock. The critical section does no I/O and calls no app code.
 */
class StateRecorder(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val processIdentifier: Provider<String>,
) : StateSnapshotSource {

    private val lock = Any()

    // insertion ordered, so that what a journal opens and closes with lists the states in the order they were declared
    private val ledgers = LinkedHashMap<String, StateLedger>()

    // read with no lock by a hosted report looking for its state
    private val declarations = ConcurrentHashMap<String, StateDeclaration>()

    private val window = StateWindow()

    @Volatile
    private var currentSnapshot: StateSnapshot = StateSnapshot.EMPTY

    private var sequence = 0L
    private var journal: StateJournal? = null
    private var journalStopped = false
    private var listedChanges = 0
    private var refusedChanges = 0
    private var globalLimitReached = false

    private val declarationHandler: EventHandler<StateDeclaration> = EventHandler(::declare)
    private val updateHandler: EventHandler<StateUpdate> = EventHandler(::update)

    /**
     * What makes events of the changes a journal lists, if the app has anything to receive them.
     */
    @Volatile
    var replay: StateReplay? = null

    /**
     * Subscribes to declarations and updates on [eventBus]. Call before any state data source is enabled, because the
     * bus does not replay a declaration to a late subscriber.
     */
    fun listenTo(eventBus: EventBus) {
        eventBus.addHandler(StateDeclaration.KEY, declarationHandler)
        eventBus.addHandler(StateUpdate.KEY, updateHandler)
    }

    override fun current(): StateSnapshot = currentSnapshot

    override fun at(timeMs: Long): StateSnapshot? = window.at(currentSnapshot, timeMs)

    /**
     * Forwards a hosted SDK's value to the data source registered under [name]. A name nothing
     * declared, or a state without a hosted receiver, increments the undeclared-update counter.
     */
    fun reportHosted(name: String, value: String, timestampMs: Long) {
        val receiver = declarations[name]?.hostedReports
        if (receiver == null) {
            StateCount.UNDECLARED_UPDATE.countOn(telemetryService)
        } else {
            receiver.onHostedReport(value, timestampMs)
        }
    }

    /**
     * Closes the journal that is open, if one is, and opens [next], if there is one, as one step: no change can be
     * recorded between the two. [partStartTimeMs] is when the session part that [next] belongs to started.
     */
    fun switchJournal(next: StateJournal?, partStartTimeMs: Long) {
        var closeCounts = 0
        var openCounts = 0
        try {
            synchronized(lock) {
                journal?.let { ended ->
                    // if making the close throws, the journal ends without one. That is a stop, counted like a
                    // failed hand-over of the close, unless the journal had stopped before
                    closeCounts = if (journalStopped || ended.stopped) 0 else flag(StateCount.JOURNAL_STOPPED)
                    try {
                        closeCounts = close(ended)
                    } catch (exc: Throwable) {
                        // the switch ends here: the journal that ended is let go, and the one after it never starts
                        journal = next
                        journalStopped = next != null
                        if (next != null) {
                            openCounts = flag(StateCount.JOURNAL_STOPPED)
                        }
                        throw exc
                    }
                }
                journal = next
                journalStopped = false
                if (next != null) {
                    // a journal takes changes only once its opening has been handed over. If making the opening
                    // throws, the journal is left as one that never started: stopped, and counted as that.
                    journalStopped = true
                    openCounts = flag(StateCount.JOURNAL_STOPPED)
                    openCounts = open(next, partStartTimeMs)
                    journalStopped = openCounts != 0
                }
            }
        } finally {
            // kept apart because both can be the same kind: two journals that stop are two stops
            count(closeCounts)
            count(openCounts)
        }
    }

    private fun declare(declaration: StateDeclaration) {
        val accepted = synchronized(lock) {
            val name = declaration.name
            if (!isValidName(name) || ledgers.containsKey(name)) {
                false
            } else {
                ledgers[name] = StateLedger(declaration)
                declarations[name] = declaration
                true
            }
        }
        if (!accepted) {
            StateCount.DECLARATION.countOn(telemetryService)
        }
    }

    private fun update(update: StateUpdate) {
        val counts = synchronized(lock) { record(update) }
        count(counts)
    }

    /**
     * Records [update] and returns the counter flags to apply after unlocking.
     */
    private fun record(update: StateUpdate): Int {
        val ledger = ledgers[update.declaration.name]
        if (ledger == null || ledger.declaration !== update.declaration) {
            return flag(StateCount.UNDECLARED_UPDATE)
        }
        if (update.droppedChanges > 0) {
            ledger.reportedDrops = saturatedSum(ledger.reportedDrops, update.droppedChanges)
        }

        val before = currentSnapshot
        val index = ledger.index
        if (index >= 0 && before.valueAt(index) == update.value && before.isGeneratedAt(index) == update.generated) {
            // a data source only sends a value its state already has to deliver a count of drops, so any other repeat
            // indicates a data source whose change detection differs from this class
            return if (update.droppedChanges > 0) 0 else flag(StateCount.REPEAT)
        }

        val after = apply(ledger, update, before)
        return account(ledger, update, after, previous = before.takeIf { index >= 0 })
    }

    /**
     * Gives the change in [update] its number and publishes the values with it in place.
     */
    private fun apply(ledger: StateLedger, update: StateUpdate, before: StateSnapshot): StateSnapshot {
        val number = ++sequence
        val now = clock.now()
        val after = if (ledger.index >= 0) {
            before.withValue(ledger.index, number, now, update.value, update.generated)
        } else {
            ledger.index = before.size
            before.withState(ledger.declaration, number, now, update.value, update.generated)
        }
        window.add(after)
        currentSnapshot = after
        return after
    }

    /**
     * Chooses how an already-applied change is accounted for: a record in the open journal, a count against
     * a limit, an out-of-session count, or nothing once the journal has stopped.
     */
    private fun account(ledger: StateLedger, update: StateUpdate, after: StateSnapshot, previous: StateSnapshot?): Int {
        val open = journal
        if (open == null) {
            ledger.changesWithNoPart = saturatedSum(ledger.changesWithNoPart, 1)
            return 0
        }
        if (journalStopped || open.stopped) {
            journalStopped = true
            return 0
        }
        ledger.lastChangeInPart = after.sequence
        return when {
            ledger.listedChanges >= ledger.declaration.changeLimit -> refuse(open, ledger, update, after.sequence, ownLimit = true)
            listedChanges >= StateLimits.GLOBAL_CHANGE_LIMIT -> refuse(open, ledger, update, after.sequence, ownLimit = false)
            else -> list(open, ledger, update, after, previous)
        }
    }

    private fun list(
        open: StateJournal,
        ledger: StateLedger,
        update: StateUpdate,
        after: StateSnapshot,
        previous: StateSnapshot?,
    ): Int {
        ledger.listedChanges++
        listedChanges++
        val change = StateJournalRecord.Change(
            sequence = after.sequence,
            timestampMs = update.timestampMs,
            name = ledger.declaration.name,
            value = update.value,
            generated = update.generated,
            // no previous value, so no attributes apply
            attributes = if (previous == null) emptyList() else keptAttributes(ledger.declaration, update),
        )
        var counts = 0
        var settlement: StateRecordSettlement? = null
        val replay = replay
        if (replay != null) {
            settlement = replay.changeListed(
                change = change,
                after = after,
                previousValue = previous?.valueAt(ledger.index),
                previousGenerated = previous?.isGeneratedAt(ledger.index) ?: false,
            )
            if (settlement == null) {
                counts = flag(StateCount.CHANGE_EVENT)
            }
        }
        return counts or handOver(open, change, settlement)
    }

    private fun refuse(open: StateJournal, ledger: StateLedger, update: StateUpdate, number: Long, ownLimit: Boolean): Int {
        ledger.refusedChanges = saturatedSum(ledger.refusedChanges, 1)
        refusedChanges = saturatedSum(refusedChanges, 1)
        val first: Boolean
        if (ownLimit) {
            first = !ledger.ownLimitReached
            ledger.ownLimitReached = true
        } else {
            first = !globalLimitReached
            globalLimitReached = true
        }
        val counts = flag(if (ownLimit) StateCount.CHANGE_LIMIT else StateCount.GLOBAL_CHANGE_LIMIT)
        if (!first) {
            return counts
        }
        // emitted on first rejection, so a journal with no close record can still account for the sequence gap
        val reached = StateJournalRecord.LimitReached(
            name = if (ownLimit) ledger.declaration.name else null,
            limit = if (ownLimit) ledger.declaration.changeLimit else StateLimits.GLOBAL_CHANGE_LIMIT,
            sequence = number,
            timestampMs = update.timestampMs,
        )
        return counts or handOver(open, reached, null)
    }

    private fun open(next: StateJournal, partStartTimeMs: Long): Int {
        val snapshot = currentSnapshot
        val counts = ArrayList<StateChangeCount>()
        for (ledger in ledgers.values) {
            if (ledger.changesWithNoPart > 0) {
                counts += StateChangeCount(ledger.declaration.name, ledger.changesWithNoPart)
                ledger.changesWithNoPart = 0
            }
        }
        val opening = StateJournalRecord.Opening(
            processIdentifier = processIdentifier(),
            sequence = snapshot.sequence,
            partStartTimeMs = partStartTimeMs,
            values = List(snapshot.size) { StateValue(snapshot.nameAt(it), snapshot.valueAt(it), snapshot.isGeneratedAt(it)) },
            notInSessionCounts = counts,
        )
        val settlement = if (snapshot.size > 0) replay?.partOpened(partStartTimeMs, snapshot) else null
        return handOver(next, opening, settlement)
    }

    private fun close(open: StateJournal): Int {
        try {
            val snapshot = currentSnapshot
            val tallies = ArrayList<StateTally>()
            for (ledger in ledgers.values) {
                if (ledger.refusedChanges > 0 || ledger.reportedDrops > 0) {
                    val refused = ledger.refusedChanges > 0
                    tallies += StateTally(
                        name = ledger.declaration.name,
                        refusedChanges = ledger.refusedChanges,
                        reportedDrops = ledger.reportedDrops,
                        changeLimit = ledger.declaration.changeLimit.takeIf { ledger.ownLimitReached },
                        finalValue = if (refused) {
                            StateValue(ledger.declaration.name, snapshot.valueAt(ledger.index), snapshot.isGeneratedAt(ledger.index))
                        } else {
                            null
                        },
                        finalSequence = ledger.lastChangeInPart.takeIf { refused },
                    )
                }
            }
            val closing = StateJournalRecord.Close(
                sequence = sequence,
                refusedChanges = refusedChanges,
                globalLimit = StateLimits.GLOBAL_CHANGE_LIMIT.takeIf { globalLimitReached },
                tallies = tallies,
            )
            return if (journalStopped || open.stopped) 0 else handOver(open, closing, null)
        } finally {
            // the counts belong to this journal and are let go with it, whatever became of its close
            ledgers.values.forEach { it.startPart() }
            listedChanges = 0
            refusedChanges = 0
            globalLimitReached = false
        }
    }

    private fun handOver(open: StateJournal, record: StateJournalRecord, settlement: StateRecordSettlement?): Int {
        if (open.handOver(record, settlement)) {
            return 0
        }
        journalStopped = true
        return flag(StateCount.JOURNAL_STOPPED)
    }

    /**
     * The attributes of [update] under keys its state declared, as alternating keys and values. Of two attributes whose
     * keys are the same once cut, the first supplied is kept.
     */
    private fun keptAttributes(declaration: StateDeclaration, update: StateUpdate): List<String> {
        // with skipped changes in between, the attributes span more than one transition
        if (update.droppedChanges > 0 || update.attributes.isEmpty() || declaration.attributeKeys.isEmpty()) {
            return emptyList()
        }
        val kept = ArrayList<String>(update.attributes.size * 2)
        for ((suppliedKey, suppliedValue) in update.attributes) {
            val key = PropertyUtils.truncate(suppliedKey, StateLimits.MAX_ATTRIBUTE_KEY_LENGTH)
            // blank is judged on the key as supplied: cut, a long blank key ends in a mark and can equal a declared one
            if (suppliedKey.isNotBlank() && key in declaration.attributeKeys && !kept.hasKey(key)) {
                kept += key
                kept += PropertyUtils.truncate(suppliedValue, StateLimits.MAX_VALUE_LENGTH)
            }
        }
        return kept
    }

    private fun List<String>.hasKey(key: String): Boolean {
        for (position in indices step 2) {
            if (this[position] == key) {
                return true
            }
        }
        return false
    }

    private fun isValidName(name: String): Boolean =
        name.length in 1..StateLimits.MAX_NAME_LENGTH && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

    private fun flag(count: StateCount): Int = 1 shl count.ordinal

    private fun count(counts: Int) {
        if (counts == 0) {
            return
        }
        for (count in COUNTS) {
            if (counts and flag(count) != 0) {
                count.countOn(telemetryService)
            }
        }
    }

    private fun saturatedSum(count: Int, added: Int): Int {
        val sum = count.toLong() + added
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    /**
     * What is counted for one state. Everything here is read and written under the recorder's lock.
     */
    private class StateLedger(val declaration: StateDeclaration) {

        /** The state's position in a snapshot, or -1 until it has a value. */
        var index = -1

        var changesWithNoPart = 0
        var reportedDrops = 0
        var listedChanges = 0
        var refusedChanges = 0
        var ownLimitReached = false
        var lastChangeInPart = 0L

        /** Lets go of what was counted for the part that just closed. */
        fun startPart() {
            reportedDrops = 0
            listedChanges = 0
            refusedChanges = 0
            ownLimitReached = false
            lastChangeInPart = 0L
        }
    }

    private companion object {
        // values() copies its array on every call, so it is read once
        private val COUNTS = StateCount.values()
    }
}
