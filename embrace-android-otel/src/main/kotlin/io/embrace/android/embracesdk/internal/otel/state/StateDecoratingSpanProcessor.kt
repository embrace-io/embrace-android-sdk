package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Gives each app span processor a wrapper around the real span, whichever rendering is configured. Writes pass through
 * to the real span unless their key is under the state prefix, in which case they are ignored. In the verbose rendering
 * the wrapper additionally exposes the start values and the end values that differ, kept outside the real span.
 */
internal class StateDecoratingSpanProcessor(
    private val delegate: SpanProcessor,
    private val capture: OtelStateCapture,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        // the span's kept values are the ones its end values later join, so a span a processor keeps from here shows those too
        val values = parentContext.get(StateContextKeys.SPAN_START)?.let {
            capture.keepVerboseValues(span.spanContext.spanId, it)
        }
        delegate.onStart(StateDecoratedSpan(span, values), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        delegate.onEnding(StateDecoratedSpan(span, capture.verboseValues(span.spanContext.spanId)))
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
 * A span as it is, showing the state values in [values] where there are any, and refusing any write under the state prefix.
 */
internal class StateDecoratedSpan(
    private val real: ReadWriteSpan,
    private val values: VerboseSpanValues?,
) : ReadWriteSpan by real {
    override val attributes: Map<String, Any>
        get() = values?.let { real.attributes + it.attributes() } ?: real.attributes

    override fun toSpanData(): SpanData = values?.let {
        StateDecoratedSpanData(real.toSpanData(), it.attributes())
    } ?: real.toSpanData()

    override fun setStringAttribute(key: String, value: String) = ifNotStateKey(key) { real.setStringAttribute(key, value) }

    override fun setBooleanAttribute(key: String, value: Boolean) = ifNotStateKey(key) {
        real.setBooleanAttribute(key, value)
    }

    override fun setLongAttribute(key: String, value: Long) = ifNotStateKey(key) { real.setLongAttribute(key, value) }

    override fun setDoubleAttribute(key: String, value: Double) = ifNotStateKey(key) { real.setDoubleAttribute(key, value) }

    override fun setStringListAttribute(key: String, value: List<String>) =
        ifNotStateKey(key) { real.setStringListAttribute(key, value) }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) =
        ifNotStateKey(key) { real.setBooleanListAttribute(key, value) }

    override fun setLongListAttribute(key: String, value: List<Long>) = ifNotStateKey(key) {
        real.setLongListAttribute(key, value)
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) =
        ifNotStateKey(key) { real.setDoubleListAttribute(key, value) }

    override fun setByteArrayAttribute(key: String, value: ByteArray) =
        ifNotStateKey(key) { real.setByteArrayAttribute(key, value) }

    override fun setAnyValueAttribute(key: String, value: AnyValue) = ifNotStateKey(key) {
        real.setAnyValueAttribute(key, value)
    }

    private inline fun ifNotStateKey(key: String, write: () -> Unit) {
        if (!isStateKey(key)) {
            write()
        }
    }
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
