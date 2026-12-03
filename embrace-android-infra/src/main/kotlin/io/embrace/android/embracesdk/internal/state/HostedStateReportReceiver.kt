package io.embrace.android.embracesdk.internal.state

/**
 * Takes a value that a hosted SDK reports for a state. A state's data source implements it, so the report is judged
 * where the state's own reports are.
 */
fun interface HostedStateReportReceiver {

    /**
     * [value] is the text the hosted SDK gave and [timestampMs] when it says the value took effect, on the SDK's clock.
     */
    fun onHostedReport(value: String, timestampMs: Long)
}
