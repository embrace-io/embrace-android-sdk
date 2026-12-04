package io.embrace.android.embracesdk.internal.state.journal

/**
 * Per-state closing summary written when a session part's journal closes normally.
 */
data class JournalStateSummary(
    val name: String,
    val refusedCount: Int,
    val reportedDropCount: Int,
    val stateLimit: Int?,
    val finalValue: String?,
    val finalIsSystem: Boolean,
    val finalSeq: Long?,
)
