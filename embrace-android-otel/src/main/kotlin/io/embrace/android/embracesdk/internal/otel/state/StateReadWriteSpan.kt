package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan

/**
 * Wrapper for the writable span passed to an app-registered span processor. Writes are forwarded, except for
 * attributes with the reserved state prefix, which are dropped so that only the SDK can set them.
 *
 * In verbose mode the wrapper also overlays state [values] on reads. The overlay is live: a wrapper retained from
 * span start reflects the end values after the span ends.
 */
internal class StateReadWriteSpan(
    private val delegate: ReadWriteSpan,
    private val values: SpanStateValues?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any> get() = values?.addTo(delegate.attributes) ?: delegate.attributes

    override fun toSpanData(): SpanData {
        val data = delegate.toSpanData()
        return if (values == null) data else StateSpanData(data, values.addTo(data.attributes))
    }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (writable(key)) {
            delegate.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (writable(key)) {
            delegate.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (writable(key)) {
            delegate.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (writable(key)) {
            delegate.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (writable(key)) {
            delegate.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (writable(key)) {
            delegate.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (writable(key)) {
            delegate.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (writable(key)) {
            delegate.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (writable(key)) {
            delegate.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (writable(key)) {
            delegate.setAnyValueAttribute(key, value)
        }
    }

    private fun writable(key: String): Boolean = !key.startsWith(StateAttributes.STEM)
}
