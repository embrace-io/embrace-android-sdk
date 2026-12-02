package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource

/**
 * What state capture adds to the SDK's OpenTelemetry pipeline. It exists only while state capture v2 runs, and serves what
 * [decision] worked out as the SDK started.
 */
class StateOtelConfig(
    val snapshotSource: StateSnapshotSource,
    private val decision: StateRenderingDecision,
) {

    constructor(
        snapshotSource: StateSnapshotSource,
        renderingSetting: String?,
        receivers: ExternalOtelConfig,
    ) : this(snapshotSource, StateRenderingDecision(renderingSetting, receivers))

    val endingSpanValues: EndingSpanValues = EndingSpanValues()

    /**
     * Whether the app has a log processor or a log exporter of its own.
     */
    val hasAppLogReceivers: Boolean
        get() = decision.hasAppLogReceivers

    /**
     * How state reaches the app's own processors and exporters, or null when the app has none.
     */
    val rendering: StateRendering?
        get() = decision.rendering

    val verbose: Boolean
        get() = decision.verbose
}
