package io.embrace.android.embracesdk.internal.state.journal

/**
 * Data for one state change record in a journal.
 */
data class JournalChangeData(
    val seq: Long,
    val timestampMs: Long,
    val stateName: String,
    val newValue: String,
    val isSystem: Boolean,
    val attributes: Map<String, String>,
)
