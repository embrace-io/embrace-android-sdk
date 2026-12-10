package io.embrace.android.embracesdk.internal.state.journal

/**
 * A count kept for one state.
 */
data class StateCountEntry(
    val name: String,
    val count: Int,
)
