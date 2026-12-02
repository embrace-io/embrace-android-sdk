package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource

/**
 * What state capture adds to the SDK's OpenTelemetry pipeline. It exists only while state capture v2 runs, and decides once, as
 * it is made when the SDK starts, what an app's own processors and exporters receive, from what the app had given the SDK by then.
 */
class StateOtelConfig(
    val snapshotSource: StateSnapshotSource,
    private val renderingSetting: String?,
    private val externalConfig: ExternalOtelConfig,
) {

    val endingSpanValues: EndingSpanValues = EndingSpanValues()

    /**
     * Whether the app has a log processor or a log exporter of its own.
     */
    val hasAppLogReceivers: Boolean =
        externalConfig.getLogRecordProcessors().isNotEmpty() || externalConfig.getLogExporters().isNotEmpty()

    /**
     * How state reaches the app's own processors and exporters, or null when the app has none.
     */
    val rendering: StateRendering? = resolveRendering(
        hasSpanReceivers = externalConfig.getSpanProcessors().isNotEmpty() || externalConfig.getSpanExporters().isNotEmpty(),
    )

    val verbose: Boolean
        get() = rendering == StateRendering.VERBOSE

    private fun resolveRendering(hasSpanReceivers: Boolean): StateRendering? = when {
        !hasAppLogReceivers && !hasSpanReceivers -> null
        renderingSetting == ASSOCIATION_SETTING -> StateRendering.ASSOCIATION
        renderingSetting == VERBOSE_SETTING -> StateRendering.VERBOSE
        hasAppLogReceivers -> StateRendering.ASSOCIATION
        else -> StateRendering.VERBOSE
    }

    private companion object {
        const val ASSOCIATION_SETTING = "association"
        const val VERBOSE_SETTING = "verbose"
    }
}
