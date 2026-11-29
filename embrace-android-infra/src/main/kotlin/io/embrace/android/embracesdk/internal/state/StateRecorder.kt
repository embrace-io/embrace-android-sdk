package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.utils.event.EventHandler

/**
 * Assigns sequence numbers to changes of every state. It holds the current snapshot and a window of recent ones, enforces each
 * state's limit and the global limit, counts changes the journal does not list, and hands records to the open journal and the replay.
 *
 * Under its lock it only does arithmetic, copies values and enqueues: no file access and no app code runs there. Counts for the
 * SDK's own telemetry are made after the lock is released.
 */
class StateRecorder(
    private val clock: Clock,
    private val counter: StateCounter = StateCounter.NONE,
    private val replay: StateReplay? = null,
    private val globalLimit: Int = GLOBAL_LIMIT,
) : StateSource {

    private val lock = Any()

    @Volatile
    private var declared: Map<String, StateDeclaration> = emptyMap()

    private var seq = 0L

    private val window = StateWindow(WINDOW_SIZE)

    private var journal: StateJournal? = null
    private var part: PartTally? = null

    /** Per-state changes made while no journal was open, since the last journal opened. */
    private val notInSession = LinkedHashMap<String, Int>()

    /** Drops reported while no journal was open. Counted when the next journal closes. */
    private val pendingDrops = LinkedHashMap<String, Int>()

    val declarationHandler: EventHandler<StateDeclaration> = EventHandler(::onDeclaration)
    val updateHandler: EventHandler<StateUpdate> = EventHandler(::onUpdate)

    override fun current(): StateSnapshot = window.newest()

    override fun snapshotAt(timeMs: Long): StateSnapshot? = window.at(timeMs)

    /**
     * The receiver for reports of [name] from a hosted SDK, or `null` if no data source declared it.
     */
    fun hostedReceiverFor(name: String): HostedStateReceiver? = declared[name]?.hostedReceiver

    fun onDeclaration(declaration: StateDeclaration) {
        val refused = synchronized(lock) {
            if (!StateDeclaration.isValidName(declaration.name) || declared.containsKey(declaration.name)) {
                true
            } else {
                declared = declared + (declaration.name to declaration)
                false
            }
        }
        if (refused) {
            counter.count(StateCount.DECLARATION_REFUSED)
        }
    }

    fun onUpdate(update: StateUpdate) {
        val outcome = synchronized(lock) { recordLocked(update) }
        outcome?.let(counter::count)
    }

    /**
     * Records [update] under the lock. Returns what to count once the lock is released.
     */
    private fun recordLocked(update: StateUpdate): StateCount? {
        val name = update.declaration.name
        val declaration = declared[name]
        if (declaration == null || declaration !== update.declaration) {
            return StateCount.UNDECLARED_UPDATE
        }
        if (update.droppedCount > 0) {
            addDrops(name, update.droppedCount)
        }
        val current = window.newest()
        val previous = current.valueOf(name)
        if (previous == update.value) {
            return if (update.droppedCount == 0) StateCount.GUARD_REPEAT else null
        }

        seq += 1
        val snapshot = current.with(name, update.value, seq)
        window.add(snapshot, recordedAt())

        val openJournal = journal
        val tally = part
        if (openJournal == null || tally == null) {
            notInSession[name] = (notInSession[name] ?: 0).saturatingPlus(1)
            return null
        }
        if (openJournal.stopped) {
            return null
        }
        refusingLimit(openJournal, tally, declaration, update.timeMs)?.let { return it }

        val change = JournalRecord.Change(
            seq = seq,
            timeMs = update.timeMs,
            name = name,
            value = update.value,
            attributes = keepDeclared(update.attributes, declaration),
        )
        val ticket = openJournal.append(change)
        val emitted = replay?.onChange(ticket, change, previous, snapshot) ?: true
        return if (emitted) null else StateCount.EVENT_LEFT_OUT
    }

    /**
     * Applies the state's own limit, then the global one, to the change just numbered. A refused change is counted for its state and
     * in the part's total, and the first refusal in a part writes a limit record. Returns the limit that refused the change, or `null`
     * if it is recorded.
     */
    private fun refusingLimit(
        openJournal: StateJournal,
        tally: PartTally,
        declaration: StateDeclaration,
        timeMs: Long,
    ): StateCount? {
        val stateTally = tally.state(declaration.name)
        stateTally.lastSeq = seq
        val refusedBy = when {
            stateTally.listed >= declaration.limit -> StateCount.STATE_LIMIT
            tally.listed >= globalLimit -> StateCount.GLOBAL_LIMIT
            else -> null
        }
        when (refusedBy) {
            StateCount.STATE_LIMIT -> if (!stateTally.limitReached) {
                stateTally.limitReached = true
                openJournal.append(JournalRecord.Limit(declaration.name, declaration.limit, seq, timeMs))
            }
            StateCount.GLOBAL_LIMIT -> if (!tally.globalLimitReached) {
                tally.globalLimitReached = true
                openJournal.append(JournalRecord.Limit(null, globalLimit, seq, timeMs))
            }
            else -> {
                stateTally.listed += 1
                tally.listed += 1
                return null
            }
        }
        stateTally.refused = stateTally.refused.saturatingPlus(1)
        tally.refused = tally.refused.saturatingPlus(1)
        return refusedBy
    }

    /**
     * Opens [newJournal] for a part that started at [startMs]. A journal still open is closed first and counted as an error.
     */
    fun beginJournal(newJournal: StateJournal, startMs: Long) {
        val overlapped = synchronized(lock) {
            val wasOpen = journal != null
            closeLocked()
            openLocked(newJournal, startMs)
            wasOpen
        }
        if (overlapped) {
            counter.count(StateCount.PART_OVERLAP)
        }
    }

    /**
     * Closes the open journal and opens [newJournal] in one step, for a part that directly follows another, so no change
     * falls between them.
     */
    fun switchJournal(newJournal: StateJournal, startMs: Long) {
        synchronized(lock) {
            closeLocked()
            openLocked(newJournal, startMs)
        }
    }

    /**
     * Closes the open journal when its part ends and no part follows directly.
     */
    fun endJournal() {
        synchronized(lock) {
            closeLocked()
        }
    }

    private fun openLocked(newJournal: StateJournal, startMs: Long) {
        val snapshot = window.newest()
        val values = ArrayList<Pair<String, StateValue>>(snapshot.size)
        for (i in 0 until snapshot.size) {
            values.add(snapshot.nameAt(i) to snapshot.valueAt(i))
        }
        val ticket = newJournal.append(JournalRecord.Open(snapshot.seq, startMs, values, LinkedHashMap(notInSession)))
        notInSession.clear()
        journal = newJournal
        part = PartTally().also { tally ->
            pendingDrops.forEach { (name, drops) -> tally.state(name).drops = drops }
            pendingDrops.clear()
        }
        if (replay != null && !snapshot.isEmpty()) {
            replay.onPartOpen(ticket, startMs, snapshot)
        }
    }

    private fun closeLocked() {
        val openJournal = journal ?: return
        val tally = part ?: PartTally()
        if (!openJournal.stopped) {
            val snapshot = window.newest()
            val states = tally.states.mapNotNull { (name, state) ->
                val count = state.refused.saturatingPlus(state.drops)
                if (count == 0) return@mapNotNull null
                StateClose(
                    name = name,
                    count = count,
                    limit = if (state.limitReached) declared[name]?.limit else null,
                    finalValue = snapshot.valueOf(name) ?: return@mapNotNull null,
                    finalSeq = state.lastSeq.takeIf { it > 0 },
                )
            }
            openJournal.append(
                JournalRecord.Close(
                    lastSeq = seq,
                    droppedChanges = tally.refused,
                    states = states,
                    globalLimit = if (tally.globalLimitReached) globalLimit else null,
                ),
            )
        }
        journal = null
        part = null
    }

    private fun addDrops(name: String, drops: Int) {
        val tally = part
        if (tally != null && journal != null) {
            val state = tally.state(name)
            state.drops = state.drops.saturatingPlus(drops)
        } else {
            pendingDrops[name] = (pendingDrops[name] ?: 0).saturatingPlus(drops)
        }
    }

    private var lastRecordedAt = Long.MIN_VALUE

    private fun recordedAt(): Long {
        val now = clock.now().coerceAtLeast(lastRecordedAt)
        lastRecordedAt = now
        return now
    }

    private class PartTally {
        val states = LinkedHashMap<String, StateTally>()
        var listed = 0
        var refused = 0
        var globalLimitReached = false

        fun state(name: String): StateTally = states.getOrPut(name, ::StateTally)
    }

    private class StateTally {
        var listed = 0
        var refused = 0
        var drops = 0
        var lastSeq = 0L
        var limitReached = false
    }

    companion object {
        const val WINDOW_SIZE: Int = 64
        const val GLOBAL_LIMIT: Int = 10_000

        /**
         * Keeps only attributes under the keys named by [declaration], truncating long keys and values.
         */
        internal fun keepDeclared(attributes: Map<String, String>, declaration: StateDeclaration): Map<String, String> {
            if (attributes.isEmpty() || declaration.keys.isEmpty()) return emptyMap()
            val kept = LinkedHashMap<String, String>()
            for (key in declaration.keys) {
                val value = attributes[key] ?: continue
                kept[cutKey(key)] = cutValue(value)
            }
            return kept
        }
    }
}

/**
 * Lock-free read access to state for logs and spans.
 */
interface StateSource {

    /** The current snapshot. */
    fun current(): StateSnapshot

    /**
     * The snapshot in effect at [timeMs] on the SDK's clock, or `null` if the time is older than the window.
     */
    fun snapshotAt(timeMs: Long): StateSnapshot?
}

internal fun Int.saturatingPlus(other: Int): Int {
    val sum = this.toLong() + other
    return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
}
