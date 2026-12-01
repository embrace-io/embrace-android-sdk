package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.atomic.AtomicReference

/**
 * Told what became of a record that was handed over for writing.
 */
fun interface StateRecordListener {

    /**
     * Called once, with whether the record reached the file.
     */
    fun onResolved(written: Boolean)
}

/**
 * One entry of a session part's record of state changes, in the form the recorder produces it.
 */
sealed class StateJournalRecord {

    private val resolution = AtomicReference<Any?>(null)

    /**
     * Registers [listener] to learn whether this record was written. If that is already known, it is told at once.
     */
    fun onResolved(listener: StateRecordListener) {
        if (!resolution.compareAndSet(null, listener)) {
            when (resolution.get()) {
                WRITTEN -> listener.onResolved(true)
                DROPPED -> listener.onResolved(false)
            }
        }
    }

    /**
     * Whether this record is already known to have reached the file.
     */
    val isWritten: Boolean
        get() = resolution.get() === WRITTEN

    /**
     * Settles whether this record was written. Only the first call has any effect.
     */
    fun resolve(written: Boolean) {
        val outcome = if (written) WRITTEN else DROPPED
        while (true) {
            val current = resolution.get()
            if (current === WRITTEN || current === DROPPED) {
                return
            }
            if (resolution.compareAndSet(current, outcome)) {
                (current as? StateRecordListener)?.onResolved(written)
                return
            }
        }
    }

    /**
     * First record of a journal: [snapshot] at the time of opening and the per-state tallies accumulated without a journal.
     */
    class Open(
        val partStartMs: Long,
        val snapshot: StateSnapshot,
        val notInSessionCounts: List<StateCount>,
    ) : StateJournalRecord() {
        val sequence: Long
            get() = snapshot.sequence
    }

    /**
     * One change of one state.
     */
    class Change(
        val sequence: Long,
        val timestampMs: Long,
        val name: String,
        val value: StateValue,
        val attributes: List<StateAttribute>,
    ) : StateJournalRecord()

    /**
     * Written once per limit per journal, when the limit first rejects a change. [name] is null for the global limit.
     */
    class LimitReached(
        val name: String?,
        val limit: Int,
        val sequence: Long,
        val timestampMs: Long,
    ) : StateJournalRecord()

    /**
     * Last record of a journal that ended normally: [lastSequence] and the totals of refused and dropped changes.
     */
    class Close(
        val lastSequence: Long,
        val refusedChanges: Int,
        val globalLimit: Int?,
        val states: List<StateCloseEntry>,
    ) : StateJournalRecord()

    /**
     * Appended by the writer after a failed append, when the file still accepts it.
     */
    class Stop : StateJournalRecord()

    private companion object {
        val WRITTEN = Any()
        val DROPPED = Any()
    }
}

class StateCount(val name: String, val count: Int)

class StateAttribute(val key: String, val value: String)

/**
 * What a part's end says of one state that has changes the part does not list.
 */
class StateCloseEntry(
    val name: String,
    val refusedChanges: Int,
    val reportedDrops: Int,
    val limit: Int?,
    val finalValue: StateValue?,
    val finalSequence: Long?,
)

/**
 * Where the recorder hands the records of the part in progress.
 */
interface StateJournal {

    /**
     * Takes [record] for writing and returns whether it could be handed on. It must not throw and must not block.
     *
     * Returning false closes the journal to further offers. It does not by itself say that [record] was dropped: an
     * implementation that queues can find the record already taken off its queue by a drain that was ending. Callers read
     * [StateJournalRecord.isWritten], which is settled by the time this returns.
     */
    fun offer(record: StateJournalRecord): Boolean

    /**
     * Claims the one count this journal gets for having stopped before its part ended. True for the first caller only, so a
     * stop that several places notice, or that is noticed after the recorder has moved on to another journal, is still counted
     * exactly once.
     */
    fun claimStop(): Boolean
}

/**
 * Told of what a part's journal lists, so that the same history can be given to the app's own log receivers.
 */
interface StateReplay {

    /**
     * A part's journal opened with [record].
     */
    fun onPartOpened(record: StateJournalRecord.Open)

    /**
     * A change was listed as [record], producing [snapshot]. [previous] is the value the state had, or null if it had none.
     * Returns false if the change was left out because too much is already waiting.
     */
    fun onChange(record: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): Boolean
}
