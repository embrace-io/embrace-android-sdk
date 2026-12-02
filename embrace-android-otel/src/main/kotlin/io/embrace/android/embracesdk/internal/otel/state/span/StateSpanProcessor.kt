package io.embrace.android.embracesdk.internal.otel.state.span

import io.embrace.android.embracesdk.internal.otel.state.OtelStateSupport
import io.embrace.android.embracesdk.internal.state.isReservedStateKey
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps an app-registered span processor so that it works with decorated spans. The decorator drops attribute writes whose
 * key is reserved for state and passes every other call through. When values are rendered on spans, it also merges them
 * into what the processor reads back; the underlying span's attributes are left alone.
 */
internal class StateSpanProcessor(
    private val delegate: SpanProcessor,
    private val support: OtelStateSupport,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        delegate.onStart(StateReadWriteSpan(span, shownLink()), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        delegate.onEnding(StateReadWriteSpan(span, shownLink()))
    }

    override fun onEnd(span: ReadableSpan) {
        val link = shownLink()
        delegate.onEnd(if (link == null) span else StateReadableSpan(span, link))
    }

    private fun shownLink(): SpanStateLink? = support.shownSpanLink()
}

private class StateReadWriteSpan(
    private val span: ReadWriteSpan,
    private val link: SpanStateLink?,
) : ReadWriteSpan by span {

    override val attributes: Map<String, Any>
        get() = link?.addValuesTo(span.attributes) ?: span.attributes

    override fun toSpanData(): SpanData = span.toSpanData().let { if (link == null) it else StateSpanData(it, link) }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (!key.isReservedStateKey()) {
            span.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (!key.isReservedStateKey()) {
            span.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (!key.isReservedStateKey()) {
            span.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (!key.isReservedStateKey()) {
            span.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (!key.isReservedStateKey()) {
            span.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (!key.isReservedStateKey()) {
            span.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (!key.isReservedStateKey()) {
            span.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (!key.isReservedStateKey()) {
            span.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (!key.isReservedStateKey()) {
            span.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (!key.isReservedStateKey()) {
            span.setAnyValueAttribute(key, value)
        }
    }
}

private class StateReadableSpan(
    private val span: ReadableSpan,
    private val link: SpanStateLink,
) : ReadableSpan by span {

    override val attributes: Map<String, Any>
        get() = link.addValuesTo(span.attributes)

    override fun toSpanData(): SpanData = StateSpanData(span.toSpanData(), link)
}
