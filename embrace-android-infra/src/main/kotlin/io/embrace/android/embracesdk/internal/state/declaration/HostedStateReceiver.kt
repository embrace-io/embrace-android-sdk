package io.embrace.android.embracesdk.internal.state.declaration

/**
 * Receives hosted SDK reports for one state; its data source applies the same checks as for native reports.
 */
fun interface HostedStateReceiver {

    /**
     * Judges a report of [text] as the state's value from [timestampMs], on the SDK's clock.
     */
    fun report(text: String, timestampMs: Long)
}
