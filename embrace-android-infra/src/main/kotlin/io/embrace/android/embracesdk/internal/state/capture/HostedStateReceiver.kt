package io.embrace.android.embracesdk.internal.state.capture

/**
 * Takes a value reported for a state from outside the SDK's own instrumentation, such as a hosted SDK's framework, and judges it
 * as the state's data source judges its own.
 */
fun interface HostedStateReceiver {
    fun report(text: String, timestampMs: Long)
}
