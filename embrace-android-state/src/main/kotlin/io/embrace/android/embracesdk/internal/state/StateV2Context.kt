package io.embrace.android.embracesdk.internal.state

/**
 * Present only in a process where the second version of state capture runs.
 *
 * @param processStartMs when the process started, on the SDK's clock: the earliest time a state report may carry
 */
class StateV2Context(
    val processStartMs: Long,
    val counter: StateCounter,
)
