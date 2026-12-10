package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.journal.RecordSettlement
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * An event for the app's own receivers that waits for its record to be written, so that no event shows something the
 * journal does not hold.
 */
sealed class PendingStateEvent : RecordSettlement {

    @Volatile
    var outcome: Outcome = Outcome.WAITING
        private set

    /**
     * Run once the record is settled. Whoever sets it checks [outcome] afterwards, as the record may already be settled.
     */
    @Volatile
    var settledListener: Runnable? = null

    override fun onSettled(written: Boolean) {
        outcome = if (written) Outcome.WRITTEN else Outcome.DROPPED
        settledListener?.run()
    }

    /**
     * @param snapshot each state's resulting value
     * @param previous the state's prior value, or null for its first
     */
    class Change(
        val record: StateJournalRecord.Change,
        val snapshot: StateSnapshot,
        val previous: StateValue?,
    ) : PendingStateEvent()

    /**
     * @param snapshot the values the part's journal opened with
     */
    class PartStart(
        val partStartMs: Long,
        val snapshot: StateSnapshot,
    ) : PendingStateEvent()

    enum class Outcome {
        WAITING,
        WRITTEN,
        DROPPED,
    }
}
