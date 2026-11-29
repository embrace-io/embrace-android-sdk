package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler

/**
 * Gives every change of every state its place in one sequence, and holds every state's value.
 *
 * All decisions are made under a single lock: the sequence number a change gets, the resulting snapshot, whether the
 * session part's journal lists the change, and what is counted when it does not. The critical section only performs
 * arithmetic, copies values and enqueues, so a report never blocks on file I/O or on app code. Reading the current
 * snapshot, or one from the recent past, needs no lock.
 *
 * A state exists once a data source has declared it. Updates arrive only as [StateUpdate]s on the event bus, and only
 * the data source that owns the state can emit them.
 */
class StateRecorder(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val listener: StateChangeListener? = null,
    private val globalLimit: Int = GLOBAL_STATE_CHANGE_LIMIT,
    windowSize: Int = STATE_WINDOW_SIZE,
) {

    private val lock = Any()
    private val window = StateWindow(windowSize)

    /**
     * Every declared state by name, read and written under [lock].
     */
    private val states = HashMap<String, DeclaredState>()

    /**
     * The sequence number most recently assigned to a change, guarded by [lock].
     */
    private var seq = 0L

    /**
     * The journal of the session part in progress, or null with none in progress, under [lock].
     */
    private var journal: StateJournal? = null

    /**
     * How many records the open journal has been handed, under [lock].
     */
    private var recordsHandedOver = 0

    /**
     * What the part in progress has listed and been refused for every state together, under [lock].
     */
    private var listedInPart = 0
    private var refusedInPart = 0
    private var globalLimitRecorded = false

    private val declarationHandler = EventHandler<StateDeclaration>(::onDeclaration)
    private val updateHandler = EventHandler<StateUpdate>(::onUpdate)

    /**
     * Where the current snapshot and the snapshot of a recent time are read, with no lock.
     */
    val snapshots: StateSnapshotSource get() = window

    /**
     * Starts listening for declarations and updates on [eventBus]. Call it before data sources begin capturing: a
     * declaration emitted before the handler exists is lost, and updates for that state would then be ignored.
     */
    fun listenOn(eventBus: EventBus) {
        eventBus.addHandler(StateDeclaration.KEY, declarationHandler)
        eventBus.addHandler(StateUpdate.KEY, updateHandler)
    }

    /**
     * Closes the journal that is open, if one is, and opens [next] for the session part that started at
     * [partStartTimeMs], if one follows, in a single critical section. A change therefore lands in exactly one journal
     * or is counted as having no session part, and cannot slip between two consecutive parts.
     */
    fun changeJournal(next: StateJournal?, partStartTimeMs: Long) {
        synchronized(lock) {
            closeJournal()
            if (next != null) {
                openJournal(next, partStartTimeMs)
            }
        }
    }

    private fun onDeclaration(declaration: StateDeclaration) {
        val accepted = synchronized(lock) {
            if (!isValidStateName(declaration.name) || states.containsKey(declaration.name)) {
                false
            } else {
                states[declaration.name] = DeclaredState(
                    declaration = declaration,
                    limit = declaration.maxChangesInPart.coerceAtLeast(0),
                    attributeKeys = declaration.attributeKeys
                        .filterNot(::isReservedStateAttributeKey)
                        .take(MAX_STATE_ATTRIBUTE_KEYS)
                        .mapTo(LinkedHashSet(), ::cutStateAttributeKey),
                )
                true
            }
        }
        if (!accepted) {
            count(DECLARATION_REFUSED)
        }
    }

    private fun onUpdate(update: StateUpdate) {
        // counters are bumped after the lock is released
        val refusal = synchronized(lock) { record(update) }
        if (refusal != null) {
            count(refusal)
        }
    }

    /**
     * Records [update] while holding the lock. Returns the SDK telemetry item to count if the update was rejected, or
     * null if it was accepted.
     */
    private fun record(update: StateUpdate): String? {
        // an update of another data source that was refused the same name is no update of this state
        val state = states[update.name]?.takeIf { it.declaration === update.declaration } ?: return UNDECLARED_UPDATE
        if (update.droppedChanges > 0) {
            state.reportedDrops = saturatingAdd(state.reportedDrops, update.droppedChanges)
        }

        // the same test the data source applied, kept here as a guard: a repeat takes no number
        val current = window.current()
        val value = StateValue(cutStateValue(update.value.text), update.value.generated)
        val previous = current.valueOf(update.name)
        if (value == previous) {
            return if (update.droppedChanges > 0) null else REPEAT_CAUGHT
        }

        val number = ++seq
        val next = current.with(number, update.name, value)
        window.add(next, clock.now())

        val open = journal
        if (open == null) {
            state.notInSession = saturatingAdd(state.notInSession, 1)
            return null
        }
        state.lastSeqInPart = number

        // once nothing more can be written for the part, nothing more is handed over or told
        return if (open.progress.stopped) null else list(open, state, update, value, previous, next)
    }

    /**
     * Hands the open journal a change made during its part, unless a limit refuses it: the state's own first, then the
     * one every state shares. In both cases the change already has a sequence number and its value is applied.
     */
    private fun list(
        open: StateJournal,
        state: DeclaredState,
        update: StateUpdate,
        value: StateValue,
        previous: StateValue?,
        next: StateSnapshot,
    ): String? = when {
        state.listed >= state.limit -> {
            refuse(open, state, ownLimit = true, next.seq, update.timeMs)
            state.limitType
        }

        listedInPart >= globalLimit -> {
            refuse(open, state, ownLimit = false, next.seq, update.timeMs)
            GLOBAL_LIMIT_REACHED
        }

        else -> {
            state.listed++
            listedInPart++
            val record = StateJournalRecord.Change(
                seq = next.seq,
                timeMs = update.timeMs,
                name = state.name,
                value = value,
                attributes = state.keep(update.attributes),
            )
            open.append(record)
            listener?.onChange(open.progress, ++recordsHandedOver, record, next, previous)
            null
        }
    }

    /**
     * Counts a change that a limit rejected, and tells the journal about the limit the first time it rejects a change
     * in this part. The change has already been given a sequence number and its value is already applied.
     */
    private fun refuse(open: StateJournal, state: DeclaredState, ownLimit: Boolean, number: Long, timeMs: Long) {
        state.refused = saturatingAdd(state.refused, 1)
        refusedInPart = saturatingAdd(refusedInPart, 1)
        if (ownLimit) {
            if (!state.ownLimitRecorded) {
                state.ownLimitRecorded = true
                recordsHandedOver++
                open.append(StateJournalRecord.LimitReached(state.name, state.limit, number, timeMs))
            }
        } else if (!globalLimitRecorded) {
            globalLimitRecorded = true
            recordsHandedOver++
            open.append(StateJournalRecord.LimitReached(null, globalLimit, number, timeMs))
        }
    }

    private fun openJournal(next: StateJournal, partStartTimeMs: Long) {
        var counts: MutableMap<String, Int>? = null
        for (state in states.values) {
            if (state.notInSession > 0) {
                val map = counts ?: LinkedHashMap<String, Int>().also { counts = it }
                map[state.name] = state.notInSession
                state.notInSession = 0
            }
        }
        val current = window.current()
        journal = next
        recordsHandedOver = 1
        next.append(StateJournalRecord.Opening(current, partStartTimeMs, counts ?: emptyMap()))
        listener?.onPartOpened(next.progress, recordsHandedOver, partStartTimeMs, current)
    }

    private fun closeJournal() {
        val open = journal ?: return
        journal = null
        val current = window.current()
        var entries: MutableList<StateCloseEntry>? = null
        for (state in states.values) {
            if (state.refused > 0 || state.reportedDrops > 0) {
                val list = entries ?: ArrayList<StateCloseEntry>().also { entries = it }
                list.add(
                    StateCloseEntry(
                        name = state.name,
                        refused = state.refused,
                        reportedDrops = state.reportedDrops,
                        ownLimit = if (state.ownLimitRecorded) state.limit else null,
                        finalValue = if (state.refused > 0) current.valueOf(state.name) else null,
                        lastSeqInPart = state.lastSeqInPart,
                    ),
                )
            }
            state.endPart()
        }
        if (!open.progress.stopped) {
            open.append(
                StateJournalRecord.Close(
                    lastSeq = seq,
                    refusedChanges = refusedInPart,
                    globalLimit = if (globalLimitRecorded) globalLimit else null,
                    states = entries ?: emptyList(),
                ),
            )
        }
        listedInPart = 0
        refusedInPart = 0
        globalLimitRecorded = false
        recordsHandedOver = 0
    }

    private fun count(type: String) {
        telemetryService.trackAppliedLimit(type, AppliedLimitType.DROP)
    }

    private fun saturatingAdd(count: Int, more: Int): Int =
        if (count > Int.MAX_VALUE - more) Int.MAX_VALUE else count + more

    /**
     * A state's declaration from its data source plus the recorder's counters for it. All mutable fields are guarded by
     * the recorder's lock.
     */
    private class DeclaredState(
        val declaration: StateDeclaration,
        val limit: Int,
        private val attributeKeys: Set<String>,
    ) {
        val name: String = declaration.name

        /** What a change of the state that its own limit refuses is counted under. */
        val limitType: String = stateLimitType(name)

        /** Changes recorded while no session part was open, since the last journal closed. */
        var notInSession = 0

        /** Changes of the state the part in progress lists, and those a limit refused. */
        var listed = 0
        var refused = 0

        /** Changes the state's instrumentation said it never passed on, kept until the next journal closes. */
        var reportedDrops = 0

        var ownLimitRecorded = false
        var lastSeqInPart = 0L

        fun endPart() {
            listed = 0
            refused = 0
            reportedDrops = 0
            ownLimitRecorded = false
            lastSeqInPart = 0L
        }

        /**
         * The attributes of a change that the state declared a key for, each cut as a state's value is.
         */
        fun keep(attributes: Map<String, String>): Map<String, String> {
            if (attributes.isEmpty() || attributeKeys.isEmpty()) {
                return emptyMap()
            }
            var kept: MutableMap<String, String>? = null
            for ((key, value) in attributes) {
                val cutKey = cutStateAttributeKey(key)
                if (cutKey in attributeKeys) {
                    val map = kept ?: LinkedHashMap<String, String>().also { kept = it }
                    map[cutKey] = cutStateValue(value)
                }
            }
            return kept ?: emptyMap()
        }
    }

    companion object {

        /**
         * What the SDK's own telemetry counts each kind of refusal under.
         */
        const val UNDECLARED_UPDATE: String = "undeclared_state_update"
        const val DECLARATION_REFUSED: String = "state_declaration"
        const val REPEAT_CAUGHT: String = "state_repeat"
        const val GLOBAL_LIMIT_REACHED: String = "state_change"

        fun stateLimitType(stateName: String): String = "${stateName}_state_data_source"
    }
}
