package io.embrace.android.embracesdk.internal.state

/**
 * The state to put on a log that describes a process other than the one writing it: that process's last known values,
 * and the [staleNames] of the states whose value here may not have been their last.
 */
class StateStamp(
    val snapshot: StateSnapshot,
    val staleNames: List<String>,
)
