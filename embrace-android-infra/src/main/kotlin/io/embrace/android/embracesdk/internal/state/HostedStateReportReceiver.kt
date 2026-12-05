package io.embrace.android.embracesdk.internal.state

/**
 * Receives state reports forwarded from a hosted SDK bridge for a single declared state.
 */
fun interface HostedStateReportReceiver {
    fun onHostedReport(value: String?, timestampMs: Long)
}
