package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps spans passed to app span processors so that, in verbose mode, they expose each state's value at start and any
 * changed value at end. The values are not stored on the real span, because a processor writing to the span it receives
 * would modify the real one.
 */
internal class StateDecoratingSpanProcessor(
    private val delegate: SpanProcessor,
    private val capture: OtelStateCapture,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        val start = parentContext.get(StateContextKeys.SPAN_START)
        if (start == null) {
            delegate.onStart(span, parentContext)
        } else {
            val values = VerboseSpanValues(start)
            delegate.onStart(StateDecoratedSpan(span) { values.attributes() }, parentContext)
        }
    }

    override fun onEnding(span: ReadWriteSpan) {
        val values = capture.verboseValues(span.spanContext.spanId)
        delegate.onEnding(if (values == null) span else StateDecoratedSpan(span, values::attributes))
    }

    override fun onEnd(span: ReadableSpan) {
        val values = capture.verboseValues(span.spanContext.spanId)
        delegate.onEnd(if (values == null) span else StateDecoratedReadableSpan(span, values.attributes()))
    }
}

/**
 * Discards the values retained for a span after all processors have seen it end.
 */
internal class StateReleasingSpanProcessor(private val capture: OtelStateCapture) : SpanProcessor {
    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
    }

    override fun onEnding(span: ReadWriteSpan) {
    }

    override fun onEnd(span: ReadableSpan) {
        capture.releaseVerboseValues(span.spanContext.spanId)
    }

    override fun isStartRequired(): Boolean = false

    override fun isEndRequired(): Boolean = true

    override fun isOnEndingRequired(): Boolean = false

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * A span as it is, with [extra] attributes added to what it shows.
 */
internal class StateDecoratedSpan(
    private val real: ReadWriteSpan,
    private val extra: () -> Map<String, String>,
) : ReadWriteSpan by real {
    override val attributes: Map<String, Any>
        get() = real.attributes + extra()

    override fun toSpanData(): SpanData = StateDecoratedSpanData(real.toSpanData(), extra())
}

internal class StateDecoratedReadableSpan(
    private val real: ReadableSpan,
    private val extra: Map<String, String>,
) : ReadableSpan by real {
    override val attributes: Map<String, Any>
        get() = real.attributes + extra

    override fun toSpanData(): SpanData = StateDecoratedSpanData(real.toSpanData(), extra)
}

internal class StateDecoratedSpanData(
    private val real: SpanData,
    private val extra: Map<String, String>,
) : SpanData by real {
    override val attributes: Map<String, Any> = real.attributes + extra
}
