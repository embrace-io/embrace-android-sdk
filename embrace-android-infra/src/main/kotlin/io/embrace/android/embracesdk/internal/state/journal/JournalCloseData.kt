package io.embrace.android.embracesdk.internal.state.journal

/**
 * Data for a journal closing record.
 */
data class JournalCloseData(
    val lastSeq: Long,
    val totalRefused: Int,
    val globalLimit: Int?,
    val stateSummaries: List<JournalStateSummary>,
)
