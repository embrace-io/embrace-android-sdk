package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateKeys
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

    private fun shownLink(): SpanStateLink? = if (support.showsValuesOnSpans) SpanStateLinkScope.current() else null
}

private class StateReadWriteSpan(
    private val span: ReadWriteSpan,
    private val link: SpanStateLink?,
) : ReadWriteSpan by span {

    override val attributes: Map<String, Any>
        get() = span.attributes.withValuesOf(link)

    override fun toSpanData(): SpanData = span.toSpanData().let { if (link == null) it else StateSpanData(it, link) }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (!StateKeys.isReserved(key)) {
            span.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (!StateKeys.isReserved(key)) {
            span.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (!StateKeys.isReserved(key)) {
            span.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (!StateKeys.isReserved(key)) {
            span.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (!StateKeys.isReserved(key)) {
            span.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (!StateKeys.isReserved(key)) {
            span.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (!StateKeys.isReserved(key)) {
            span.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (!StateKeys.isReserved(key)) {
            span.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (!StateKeys.isReserved(key)) {
            span.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (!StateKeys.isReserved(key)) {
            span.setAnyValueAttribute(key, value)
        }
    }
}

private class StateReadableSpan(
    private val span: ReadableSpan,
    private val link: SpanStateLink,
) : ReadableSpan by span {

    override val attributes: Map<String, Any>
        get() = span.attributes.withValuesOf(link)

    override fun toSpanData(): SpanData = StateSpanData(span.toSpanData(), link)
}

/**
 * A finished span as the app's exporters are given it where state values are shown: the span's own data with the values
 * added to its attributes.
 */
internal class StateSpanData(
    private val data: SpanData,
    private val link: SpanStateLink,
) : SpanData by data {

    override val attributes: Map<String, Any>
        get() = data.attributes.withValuesOf(link)
}

internal fun Map<String, Any>.withValuesOf(link: SpanStateLink?): Map<String, Any> {
    val values = link?.valueAttributes()
    return if (values.isNullOrEmpty()) this else this + values
}
