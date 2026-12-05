package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordHandle

/**
 * Receives session-part snapshots and listed state changes for optional external OpenTelemetry
 * replay. [StateRecorder] calls both methods under its lock after the journal record has been
 * handed over, so implementations must only enqueue without blocking, taking another lock, or
 * calling back into [StateRecorder]. A throw from either method leaves [StateRecorder], which
 * assumes the event was not queued: [enqueueChange] throws count [StateV2Constants.LIMIT_CHANGE_EVENT]
 * while keeping the change recorded; [enqueueSnapshot] throws propagate without counting an event drop.
 */
interface StateReplaySink {

    fun enqueueSnapshot(
        partStartTimeMs: Long,
        snapshot: StateSnapshot,
        journalHandle: StateJournalRecordHandle,
    )

    /**
     * Returns false when the change event was dropped because the waiting limit was reached,
     * causing [StateRecorder] to count [StateV2Constants.LIMIT_CHANGE_EVENT].
     */
    fun enqueueChange(
        change: JournalChangeData,
        snapshot: StateSnapshot,
        previousEntry: StateEntry?,
        journalHandle: StateJournalRecordHandle,
    ): Boolean
}
