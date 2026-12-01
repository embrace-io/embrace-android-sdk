package io.embrace.android.embracesdk.internal.state

/**
 * Receives a value for a state that came from a layer hosted on top of the SDK instead of from the state's own instrumentation.
 */
fun interface HostedStateReportHandler {

    /**
     * Called with the reported [value] and the time it took effect, in milliseconds by the SDK's clock.
     */
    fun onHostedReport(value: String, timestampMs: Long)
}
