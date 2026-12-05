package io.embrace.android.embracesdk.internal.state.model

/**
 * Takes what a hosted SDK reports for a state, on behalf of the state's declaring data source.
 */
fun interface HostedStateReceiver {
    fun onHostedReport(text: String, timestampMs: Long)
}
