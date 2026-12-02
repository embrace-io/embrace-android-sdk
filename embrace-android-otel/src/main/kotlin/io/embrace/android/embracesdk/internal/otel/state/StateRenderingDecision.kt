package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.state.StateRendering

/**
 * Decides, once at startup, how much state reaches the receivers an app registered. It reads the same frozen receiver list the
 * pipeline is built from, so the receivers the decision assumes are exactly the ones that end up wired in.
 */
class StateRenderingDecision(renderingSetting: String?, receivers: ExternalOtelConfig) {

    /**
     * True when the app registered any log receiver, processor or exporter: the plain stamp and the replay exist only for those.
     */
    val hasAppLogReceivers: Boolean = receivers.getLogRecordProcessors().isNotEmpty() || receivers.getLogExporters().isNotEmpty()

    /**
     * How state reaches the app's own processors and exporters, or null when the app has none.
     */
    val rendering: StateRendering? = when {
        !hasAppLogReceivers && receivers.getSpanProcessors().isEmpty() && receivers.getSpanExporters().isEmpty() -> null
        renderingSetting == ASSOCIATION_SETTING -> StateRendering.ASSOCIATION
        renderingSetting == VERBOSE_SETTING -> StateRendering.VERBOSE
        hasAppLogReceivers -> StateRendering.ASSOCIATION
        else -> StateRendering.VERBOSE
    }

    val verbose: Boolean
        get() = rendering == StateRendering.VERBOSE

    private companion object {
        const val ASSOCIATION_SETTING = "association"
        const val VERBOSE_SETTING = "verbose"
    }
}
