package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.state.StateRendering

/**
 * What an app's own processors and exporters are given of state, worked out once as the SDK starts from the receivers it builds
 * its pipeline from, so that no receiver is counted for the rendering and not served, or served and not counted.
 */
class StateRenderingDecision(renderingSetting: String?, receivers: ExternalOtelConfig) {

    /**
     * Whether the app has a log processor or a log exporter of its own, which is what the plain stamp and the replay are for.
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
