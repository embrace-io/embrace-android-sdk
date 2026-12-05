package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.state.StateSpanLink
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps a [SpanProcessor] supplied by the SDK user so that it never sees spans that are private to Embrace,
 * and sees nothing at all once [exportCheck] fails. Where state capture v2 runs, [stateLink] says what the processor is handed.
 */
internal class PrivateTelemetryFilteringSpanProcessor(
    private val delegate: SpanProcessor,
    private val stateLink: () -> StateSpanLink?,
    private val exportCheck: () -> Boolean,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        if (shouldForward(span)) {
            delegate.onStart(stateLink()?.viewAtStart(span, parentContext) ?: span, parentContext)
        }
    }

    override fun onEnding(span: ReadWriteSpan) {
        if (shouldForward(span)) {
            delegate.onEnding(stateLink()?.viewWhileEnding(span) ?: span)
        }
    }

    override fun onEnd(span: ReadableSpan) {
        if (shouldForward(span)) {
            delegate.onEnd(stateLink()?.viewEnded(span) ?: span)
        }
    }

    private fun shouldForward(span: ReadableSpan): Boolean = exportCheck() && !span.attributes.containsKey(PrivateSpan.key)
}
