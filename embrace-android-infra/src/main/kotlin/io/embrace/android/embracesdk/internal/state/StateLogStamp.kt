package io.embrace.android.embracesdk.internal.state

/**
 * The values a log is stamped with when they are not the ones that hold now, such as those of a process that died, with the names
 * of the states whose values may not be the last they had.
 */
data class StateLogStamp(
    val snapshot: StateSnapshot,
    val staleNames: Set<String>,
)
