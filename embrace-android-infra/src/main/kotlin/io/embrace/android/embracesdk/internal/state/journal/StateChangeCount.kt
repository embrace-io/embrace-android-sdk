package io.embrace.android.embracesdk.internal.state.journal

/**
 * A count of changes of the state named [name].
 */
data class StateChangeCount(
    val name: String,
    val count: Int,
)
