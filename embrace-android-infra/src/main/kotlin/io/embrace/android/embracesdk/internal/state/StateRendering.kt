package io.embrace.android.embracesdk.internal.state

/**
 * Rendering mode for external OpenTelemetry receivers.
 */
enum class StateRendering {
    ASSOCIATION,
    VERBOSE,
    ;

    companion object {
        fun resolve(
            configured: String?,
            hasLogReceivers: Boolean,
            hasSpanReceivers: Boolean,
        ): StateRendering = when (configured) {
            StateV2Constants.RENDERING_ASSOCIATION -> ASSOCIATION
            StateV2Constants.RENDERING_VERBOSE -> VERBOSE
            else -> if (hasLogReceivers) {
                ASSOCIATION
            } else if (hasSpanReceivers) {
                VERBOSE
            } else {
                ASSOCIATION
            }
        }
    }
}
