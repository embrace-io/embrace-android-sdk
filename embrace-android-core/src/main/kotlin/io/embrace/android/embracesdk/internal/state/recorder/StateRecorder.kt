package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.countState
import io.embrace.android.embracesdk.internal.state.cutStateKey
import io.embrace.android.embracesdk.internal.state.cutStateValue
import io.embrace.android.embracesdk.internal.state.declaration.StateDeclaration
import io.embrace.android.embracesdk.internal.state.declaration.StateUpdate
import io.embrace.android.embracesdk.internal.state.isReservedStateKey
import io.embrace.android.embracesdk.internal.state.isValidStateName
import io.embrace.android.embracesdk.internal.state.replay.StateEventQueue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshotReader
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.ConcurrentHashMap

/**
 * Central sequencer for state capture v2: assigns process-wide sequence numbers, keeps the latest snapshot and a short history, and
 * applies per-state and global limits.
 *
 * The lock guards only in-memory work (counters, copying values, queue inserts and a clock read) so callers never block on I/O or
 * app callbacks. Accepted changes go to the open journal and, if present, to [events]; with no journal open only a per-state counter
 * is kept.
 *
 * The clock is read before any field is touched, and nothing between that and the journal hand-off can throw, so a failed update leaves
 * no partial state. If [events] throws, the change is kept and only its event is lost.
 */
class StateRecorder(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val processIdentifier: () -> String,
    private val events: StateEventQueue?,
) : StateSnapshotReader {

    private val lock = Any()
    private val window = StateWindow()
    private val declarations = ConcurrentHashMap<String, AcceptedDeclaration>()

    // guarded by lock
    private var seq = 0L
    private var journal: StateJournal? = null
    private val tallies = HashMap<String, Tally>()
    private val notInSession = HashMap<String, Int>()
    private var partRefused = 0
    private var globalListed = 0
    private var globalLimitRecorded = false

    override fun current(): StateSnapshot = window.currentSnapshot

    override fun at(timeMs: Long): StateSnapshot? = window.at(timeMs)

    /**
     * Registers [declaration] if its name is valid and unused. Registrations are permanent, so later declarations of the same name are
     * rejected.
     */
    fun declare(declaration: StateDeclaration) {
        val candidate = if (declaration.name.isValidStateName()) AcceptedDeclaration(declaration) else null
        val accepted = candidate != null && synchronized(lock) {
            declarations.putIfAbsent(declaration.name, candidate) == null
        }
        if (!accepted) {
            telemetryService.countState(StateCount.DECLARATION)
        }
    }

    /**
     * Routes a hosted SDK report for [name] to the declaring data source's receiver. Without one the report is dropped and counted
     * under the undeclared-update count.
     */
    fun hostedReport(name: String, text: String, timestampMs: Long) {
        val receiver = declarations[name]?.declaration?.hostedReceiver
        if (receiver == null) {
            telemetryService.countState(StateCount.UNDECLARED_UPDATE)
            return
        }
        receiver.report(text, timestampMs)
    }

    /**
     * Records [update] synchronously on the caller's thread.
     */
    fun update(update: StateUpdate) {
        val outcome = synchronized(lock) { record(update) }
        outcome.count?.let(telemetryService::countState)
        outcome.failure?.let { throw it }
    }

    private fun record(update: StateUpdate): Outcome {
        val now = clock.now()
        val accepted = declarations[update.declaration.name]?.takeIf { it.declaration === update.declaration }
            ?: return Outcome.of(StateCount.UNDECLARED_UPDATE)
        val name = accepted.declaration.name
        if (update.droppedChanges > 0) {
            val tally = tally(name)
            tally.dropped = tally.dropped.plusCapped(update.droppedChanges)
        }
        val snapshot = window.currentSnapshot
        val previous = snapshot.valueOf(name)
        if (previous == update.value) {
            return if (update.droppedChanges > 0) Outcome.NONE else Outcome.of(StateCount.REPEAT)
        }
        seq++
        val changed = snapshot.withValue(seq, name, update.value)
        window.add(changed, now)

        val part = journal
        return when {
            part == null -> {
                notInSession[name] = (notInSession[name] ?: 0).plusCapped(1)
                Outcome.NONE
            }
            part.stopped -> Outcome.NONE
            else -> list(part, accepted, update, changed, previous)
        }
    }

    /**
     * Lists a change in the open journal [part], unless a limit refuses it.
     */
    private fun list(
        part: StateJournal,
        accepted: AcceptedDeclaration,
        update: StateUpdate,
        changed: StateSnapshot,
        previous: StateValue?,
    ): Outcome {
        val name = accepted.declaration.name
        val tally = tally(name)
        tally.lastSeq = seq
        if (tally.listed >= accepted.limit) {
            refuseForOwnLimit(part, tally, name, accepted.limit, update.timestampMs)
            return Outcome.of(StateCount.CHANGE_LIMIT)
        }
        if (globalListed >= StateLimits.GLOBAL_CHANGE_LIMIT) {
            refuseForGlobalLimit(part, tally, update.timestampMs)
            return Outcome.of(StateCount.GLOBAL_CHANGE_LIMIT)
        }
        tally.listed++
        globalListed++
        val record = JournalRecord.Change(seq, update.timestampMs, name, update.value, accepted.keep(update.attributes))
        val queue = events ?: return Outcome.NONE.also { part.offer(record, null) }
        val event = queue.changeEvent(record, changed, previous)
        part.offer(record, event)
        return try {
            if (queue.tell(event)) Outcome.NONE else Outcome.of(StateCount.CHANGE_EVENT)
        } catch (exc: Throwable) {
            Outcome(StateCount.CHANGE_EVENT, exc)
        }
    }

    /**
     * Closes any open journal and opens [starting], if not null, atomically under the lock so every update lands in exactly one of
     * them. [partStartMs] is the new part's start time.
     *
     * On an exception, any journal left half-done (unclosed, opening never queued, or missing its snapshot event) is stopped before
     * the exception propagates.
     */
    fun changePart(starting: StateJournal?, partStartMs: Long) {
        var stage = Stage.BEFORE_CLOSE
        try {
            val process = processIdentifier()
            synchronized(lock) {
                journal?.let {
                    close(it)
                    // tallies so far go into this close record; anything reported later accrues for the next part
                    tallies.clear()
                }
                journal = null
                stage = Stage.CLOSED
                if (starting != null) {
                    val snapshot = window.currentSnapshot
                    val event = if (snapshot.isEmpty) null else events?.snapshotEvent(seq, partStartMs, snapshot)
                    starting.offer(opening(process, partStartMs, snapshot), event)
                    stage = Stage.OPENED
                    notInSession.clear()
                    partRefused = 0
                    globalListed = 0
                    globalLimitRecorded = false
                    journal = starting
                    event?.let { checkNotNull(events).tell(it) }
                }
            }
        } catch (exc: Throwable) {
            stopAfterThrow(stage, starting)
            throw exc
        }
    }

    private fun stopAfterThrow(stage: Stage, starting: StateJournal?) {
        synchronized(lock) {
            if (stage == Stage.BEFORE_CLOSE) {
                journal?.let {
                    it.stopWithoutRecord()
                    tallies.clear()
                }
            }
            if (stage != Stage.OPENED) {
                // keep the tallies when the new journal fails to open
                notInSession.clear()
                partRefused = 0
                globalListed = 0
                globalLimitRecorded = false
            }
            starting?.stopWithoutRecord()
            journal = starting
        }
    }

    private fun close(part: StateJournal) {
        if (part.stopped) {
            return
        }
        val snapshot = window.currentSnapshot
        val names = (0 until snapshot.size).map(snapshot::nameAt) + tallies.keys.filter { snapshot.valueOf(it) == null }
        val states = names.mapNotNull { name ->
            tallies[name]?.takeIf { it.refused > 0 || it.dropped > 0 }?.let { tally -> stateClose(name, tally, snapshot) }
        }
        val globalLimit = if (globalLimitRecorded) StateLimits.GLOBAL_CHANGE_LIMIT else null
        part.offer(JournalRecord.Close(seq, partRefused, states, globalLimit), null)
    }

    private fun stateClose(name: String, tally: Tally, snapshot: StateSnapshot): JournalRecord.StateClose {
        val refused = tally.refused > 0
        return JournalRecord.StateClose(
            name = name,
            refused = tally.refused,
            dropped = tally.dropped,
            ownLimit = if (tally.ownLimitRecorded) declarations[name]?.limit else null,
            finalValue = if (refused) snapshot.valueOf(name) else null,
            finalSeq = if (refused) tally.lastSeq else null,
        )
    }

    private fun opening(process: String, partStartMs: Long, snapshot: StateSnapshot): JournalRecord.Opening {
        val values = ArrayList<JournalRecord.NamedValue>(snapshot.size)
        val counts = ArrayList<JournalRecord.NamedCount>()
        for (index in 0 until snapshot.size) {
            val name = snapshot.nameAt(index)
            values.add(JournalRecord.NamedValue(name, snapshot.valueAt(index)))
            notInSession[name]?.let { counts.add(JournalRecord.NamedCount(name, it)) }
        }
        return JournalRecord.Opening(process, seq, partStartMs, values, counts)
    }

    private fun refuseForOwnLimit(part: StateJournal, tally: Tally, name: String, limit: Int, timestampMs: Long) {
        refuse(tally)
        if (!tally.ownLimitRecorded) {
            tally.ownLimitRecorded = true
            part.offer(JournalRecord.Limit(name, limit, seq, timestampMs), null)
        }
    }

    private fun refuseForGlobalLimit(part: StateJournal, tally: Tally, timestampMs: Long) {
        refuse(tally)
        if (!globalLimitRecorded) {
            globalLimitRecorded = true
            part.offer(JournalRecord.Limit(null, StateLimits.GLOBAL_CHANGE_LIMIT, seq, timestampMs), null)
        }
    }

    private fun refuse(tally: Tally) {
        tally.refused = tally.refused.plusCapped(1)
        partRefused = partRefused.plusCapped(1)
    }

    private fun tally(name: String): Tally = tallies.getOrPut(name, ::Tally)

    private fun Int.plusCapped(other: Int): Int = (toLong() + other).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /**
     * A declaration the recorder accepted, with its limit taken as at least 0 and the attribute keys it keeps: at most
     * [StateLimits.MAX_DECLARED_KEYS], in the order declared, each cut, with none blank, reserved or declared twice.
     */
    private class AcceptedDeclaration(val declaration: StateDeclaration) {
        val limit: Int = declaration.changeLimit.coerceAtLeast(0)

        private val keys: Set<String> = declaration.attributeKeys.asSequence()
            .filterNot(String::isBlank)
            .map(String::cutStateKey)
            .filterNot(String::isReservedStateKey)
            .distinct()
            .take(StateLimits.MAX_DECLARED_KEYS)
            .toCollection(LinkedHashSet())

        /**
         * Filters to declared keys (first wins when two truncate to the same key) and truncates values.
         */
        fun keep(attributes: Map<String, String>): Map<String, String> {
            if (attributes.isEmpty() || keys.isEmpty()) {
                return emptyMap()
            }
            val kept = LinkedHashMap<String, String>()
            for ((key, value) in attributes) {
                val cut = key.cutStateKey()
                if (cut in keys && cut !in kept) {
                    kept[cut] = value.cutStateValue()
                }
            }
            return kept
        }
    }

    /**
     * Per-state counters for the current session part.
     */
    private class Tally {
        var listed = 0
        var refused = 0
        var dropped = 0
        var lastSeq = 0L
        var ownLimitRecorded = false
    }

    /**
     * Work deferred until after the lock is released: an internal telemetry count and an exception to rethrow.
     */
    private class Outcome(val count: StateCount?, val failure: Throwable?) {
        companion object {
            val NONE: Outcome = Outcome(null, null)
            private val counts = StateCount.values().associateWith { Outcome(it, null) }

            fun of(count: StateCount): Outcome = counts.getValue(count)
        }
    }

    private enum class Stage {
        BEFORE_CLOSE,
        CLOSED,
        OPENED,
    }
}
