package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan

/**
 * Delegates to the real span but drops attribute writes whose key is reserved for state capture. With verbose values, reads
 * include them while the span itself never stores them.
 */
internal class StateReadWriteSpan(
    private val delegate: ReadWriteSpan,
    private val values: StateSpanValues?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any>
        get() = values?.let { delegate.attributes + it.verboseAttributes() } ?: delegate.attributes

    override fun toSpanData(): SpanData = values?.let { StateSpanData(delegate.toSpanData(), it.verboseAttributes()) }
        ?: delegate.toSpanData()

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (!StateAttributeKeys.isReserved(key)) {
            delegate.setAnyValueAttribute(key, value)
        }
    }
}
