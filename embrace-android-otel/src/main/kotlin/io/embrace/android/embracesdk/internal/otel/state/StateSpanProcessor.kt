package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps a span processor the app gave the SDK, so the spans it is handed refuse writes under the SDK's state stem and, in the
 * verbose rendering, show the span's state values.
 */
internal class StateSpanProcessor(
    private val delegate: SpanProcessor,
    private val config: StateOtelConfig,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        val values = if (config.verbose) parentContext.get(StateContextKeys.SPAN_STATE) else null
        delegate.onStart(StateReadWriteSpan(span, values), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        val values = if (config.verbose) config.endingSpanValues.current() else null
        delegate.onEnding(StateReadWriteSpan(span, values))
    }

    override fun onEnd(span: ReadableSpan) {
        val values = if (config.verbose) config.endingSpanValues.current() else null
        delegate.onEnd(values?.let { StateReadableSpan(span, it) } ?: span)
    }
}
