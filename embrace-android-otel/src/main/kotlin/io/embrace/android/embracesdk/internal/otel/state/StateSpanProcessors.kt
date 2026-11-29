package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps one of the app's span processors so each callback receives a span decorated with the state values: at start,
 * while ending, and once ended.
 */
internal class StateDecoratingSpanProcessor(
    private val delegate: SpanProcessor,
    private val values: SpanStateValues,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        delegate.onStart(values.decorate(span), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        delegate.onEnding(values.decorate(span))
    }

    override fun onEnd(span: ReadableSpan) {
        delegate.onEnd(values.decorate(span))
    }
}

/**
 * Releases the tracked state values of a span after all processors have seen it end. It must be registered last.
 */
internal class StateValuesReleaseProcessor(
    private val values: SpanStateValues,
) : SpanProcessor {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
    }

    override fun onEnding(span: ReadWriteSpan) {
    }

    override fun onEnd(span: ReadableSpan) {
        values.release(span.spanContext.spanId)
    }

    override fun isStartRequired(): Boolean = false
    override fun isEndRequired(): Boolean = true
    override fun isOnEndingRequired(): Boolean = false
    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
