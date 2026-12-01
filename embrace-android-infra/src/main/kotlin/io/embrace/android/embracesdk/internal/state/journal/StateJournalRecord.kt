package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import java.util.concurrent.atomic.AtomicReference

/**
 * One entry of a session part's record of state changes, in the form the recorder produces it.
 */
sealed class StateJournalRecord {

    // Holds null, the listener itself, or a Settlement: storing the listener unwrapped avoids an allocation per change.
    private val resolution = AtomicReference<Any?>(null)

    /**
     * Registers the one [listener] to learn whether this record was written. If that is already known, it is told at once.
     * A second listener registered while the record is unsettled is ignored.
     */
    fun setResolutionListener(listener: StateRecordListener) {
        if (!resolution.compareAndSet(null, listener)) {
            (resolution.get() as? Settlement)?.let { listener.onResolved(it == Settlement.WRITTEN) }
        }
    }

    /**
     * Whether this record is already known to have reached the file.
     */
    val isWritten: Boolean
        get() = resolution.get() === Settlement.WRITTEN

    /**
     * Settles whether this record was written. Only the first call has any effect.
     */
    fun resolve(written: Boolean) {
        val outcome = if (written) Settlement.WRITTEN else Settlement.DROPPED
        while (true) {
            val current = resolution.get()
            if (current is Settlement) {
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

    /**
     * Where a record is in being settled. [Written] and [Dropped] are shared instances so that settling allocates nothing.
     */
    private enum class Settlement {
        WRITTEN,
        DROPPED,
    }
}
