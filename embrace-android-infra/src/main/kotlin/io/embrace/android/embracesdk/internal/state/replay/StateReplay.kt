package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement

/**
 * Turns what a journal lists into events for the app's own log receivers. The recorder calls it while holding its
 * lock, so an implementation only queues: the events are built and emitted elsewhere, each once its record is written.
 */
interface StateReplay {

    /**
     * A session part opened with [snapshot], which holds at least one value. Returns what to settle with the part's
     * opening record.
     */
    fun partOpened(partStartTimeMs: Long, snapshot: StateSnapshot): StateRecordSettlement

    /**
     * [change] was journaled and resulted in [after]. [previousValue] is the prior value of that state, or null
     * if this is its first. Returns what to settle with the change's record, or null if the event is left out because
     * too many are waiting.
     */
    fun changeListed(
        change: StateJournalRecord.Change,
        after: StateSnapshot,
        previousValue: String?,
        previousGenerated: Boolean,
    ): StateRecordSettlement?
}
