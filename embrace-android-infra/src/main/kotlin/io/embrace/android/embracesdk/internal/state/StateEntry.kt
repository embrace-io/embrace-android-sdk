package io.embrace.android.embracesdk.internal.state

/**
 * One state's value as it stands in a [StateSnapshot]. [generated] is true when the SDK made the value up itself rather than
 * observing it, such as a placeholder held until the first real value arrives.
 */
data class StateEntry(
    val name: String,
    val value: String,
    val generated: Boolean,
)
