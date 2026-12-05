package io.embrace.android.embracesdk.internal.state.journal

/**
 * Data for a limit-reached record written the first time a state's own limit or the global limit
 * refuses a change in a session part. [stateName] is null for the global limit.
 */
data class JournalLimitData(
    val stateName: String?,
    val limitValue: Int,
    val seq: Long,
    val timestampMs: Long,
)
