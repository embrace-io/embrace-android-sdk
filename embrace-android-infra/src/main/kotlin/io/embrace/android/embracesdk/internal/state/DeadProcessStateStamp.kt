package io.embrace.android.embracesdk.internal.state

/**
 * State values reconstructed from a dead process's journal, passed explicitly to the native crash
 * log call so they can never bleed onto another log of the current process.
 */
data class DeadProcessStateStamp(
    val seq: Long,
    val entries: List<StateEntry>,
    val staleStates: Set<String>,
)
