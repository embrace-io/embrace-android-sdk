package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.span.SpanStateLink
import io.embrace.android.embracesdk.internal.otel.state.span.SpanStateLinkScope
import io.embrace.android.embracesdk.internal.state.StateRecorder

/**
 * What the OpenTelemetry layer needs in order to put state on logs and spans. It exists only in a process where state is
 * captured through the ordered recorder.
 *
 * Which receivers the app has, and so the rendering, is read once on first use, which is after the app's last chance to
 * register one.
 */
class OtelStateSupport(
    val recorder: StateRecorder,
    private val externalConfig: ExternalOtelConfig,
    private val configuredRendering: String?,
) {

    val spanLinkScope = SpanStateLinkScope()

    /**
     * Whether the app registered a log record processor or exporter.
     */
    val receivesLogs: Boolean by lazy {
        externalConfig.getLogExporters().isNotEmpty() || externalConfig.getLogRecordProcessors().isNotEmpty()
    }

    private val receivesSpans: Boolean by lazy {
        externalConfig.getSpanExporters().isNotEmpty() || externalConfig.getSpanProcessors().isNotEmpty()
    }

    /**
     * The rendering in force, or null when the app has nothing to receive one.
     */
    val rendering: StateRendering? by lazy {
        StateRendering.resolve(configuredRendering, receivesLogs, receivesSpans)
    }

    /**
     * Whether the values, and not just the numbers, are shown to the app's span receivers.
     */
    val showsValuesOnSpans: Boolean
        get() = rendering?.showsValues == true

    /**
     * The link of the span starting or ending on this thread, if the app's span receivers are shown the values.
     */
    fun shownSpanLink(): SpanStateLink? = if (showsValuesOnSpans) spanLinkScope.current() else null
}
