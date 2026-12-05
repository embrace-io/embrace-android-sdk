package io.embrace.android.embracesdk.internal.state.journal

/**
 * Settlement outcome of a single queued journal record.
 */
enum class StateJournalRecordSettlement {
    PENDING,
    WRITTEN,
    DROPPED,
}
