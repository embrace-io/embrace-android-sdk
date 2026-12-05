package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan

/**
 * The span an app's own processor is handed while the span is still writable. All writes pass through to the wrapped
 * span except one to a key beneath the stem that the SDK links state under, which is dropped. Where each state's value
 * is shown on a span, it shows them among the span's attributes, and so does any copy taken of it.
 *
 * @param link what the span shows of state, or null if it shows nothing
 */
internal class StemGuardedSpan(
    private val delegate: ReadWriteSpan,
    private val link: SpanStateLink?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any>
        get() = delegate.attributes.let { link?.shownWith(it) ?: it }

    override fun toSpanData(): SpanData = delegate.toSpanData().let {
        if (link == null) it else SpanDataWithState(it, link)
    }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (isOpen(key)) {
            delegate.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (isOpen(key)) {
            delegate.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (isOpen(key)) {
            delegate.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (isOpen(key)) {
            delegate.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (isOpen(key)) {
            delegate.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (isOpen(key)) {
            delegate.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (isOpen(key)) {
            delegate.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (isOpen(key)) {
            delegate.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (isOpen(key)) {
            delegate.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (isOpen(key)) {
            delegate.setAnyValueAttribute(key, value)
        }
    }

    private fun isOpen(key: String): Boolean = !key.startsWith(StateAttributes.STEM)
}
