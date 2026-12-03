package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps a span processor the app added, where spans are linked to state, so that it is handed spans as the app is
 * meant to see them: it cannot write under the state stem, and in the verbose rendering it reads state values that
 * the span itself never carries.
 */
internal class StateSpanProcessor(
    private val delegate: SpanProcessor,
    private val spanRepository: SpanRepository,
    private val rendering: StateRendering,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        delegate.onStart(StateReadWriteSpan(span, parentContext.getSpanStateValues()), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        delegate.onEnding(StateReadWriteSpan(span, valuesOf(span)))
    }

    override fun onEnd(span: ReadableSpan) {
        // an ended span that shows no values can only be read, so the SDK's own is handed over as it is
        val values = valuesOf(span)
        delegate.onEnd(if (values == null) span else StateReadableSpan(span, values))
    }

    /**
     * The values the span shows, which the span it came from holds until it has ended.
     */
    private fun valuesOf(span: ReadableSpan): SpanStateValues? = when (rendering) {
        StateRendering.VERBOSE -> spanRepository.getEmbraceSpan(span.spanContext.spanId)?.stateValues
        StateRendering.ASSOCIATION -> null
    }
}
