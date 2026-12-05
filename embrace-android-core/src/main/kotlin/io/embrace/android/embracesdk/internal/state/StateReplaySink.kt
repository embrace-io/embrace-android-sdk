package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordHandle

/**
 * Sink notified of session-part snapshots and listed state changes for optional external
 * OpenTelemetry replay.
 */
interface StateReplaySink {

    fun enqueueSnapshot(
        partStartTimeMs: Long,
        snapshot: StateSnapshot,
        journalHandle: StateJournalRecordHandle,
    )

    fun enqueueChange(
        change: JournalChangeData,
        snapshot: StateSnapshot,
        previousEntry: StateEntry?,
        journalHandle: StateJournalRecordHandle,
    ): Boolean
}
