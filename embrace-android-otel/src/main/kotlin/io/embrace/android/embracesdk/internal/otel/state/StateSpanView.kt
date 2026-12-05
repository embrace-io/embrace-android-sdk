package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.isUnderStateStem
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan

/**
 * Wrapper passed to app span processors under v2. Writes go to [delegate] except `emb.app.state.` keys, which are silently ignored.
 * When verbose, reads (and [toSpanData] copies) also include [entry]'s values without writing them to the real span.
 */
internal class StateSpanView(
    private val delegate: ReadWriteSpan,
    private val entry: VerboseSpanEntry?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any>
        get() = entry?.let { delegate.attributes + it.values() } ?: delegate.attributes

    override fun toSpanData(): SpanData = entry?.let {
        VerboseSpanData(delegate.toSpanData(), it.values())
    } ?: delegate.toSpanData()

    override fun setBooleanAttribute(key: String, value: Boolean) = guard(key) { delegate.setBooleanAttribute(key, value) }

    override fun setStringAttribute(key: String, value: String) = guard(key) { delegate.setStringAttribute(key, value) }

    override fun setLongAttribute(key: String, value: Long) = guard(key) { delegate.setLongAttribute(key, value) }

    override fun setDoubleAttribute(key: String, value: Double) = guard(key) { delegate.setDoubleAttribute(key, value) }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) = guard(key) {
        delegate.setBooleanListAttribute(key, value)
    }

    override fun setStringListAttribute(key: String, value: List<String>) = guard(key) {
        delegate.setStringListAttribute(key, value)
    }

    override fun setLongListAttribute(key: String, value: List<Long>) = guard(key) {
        delegate.setLongListAttribute(key, value)
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) = guard(key) {
        delegate.setDoubleListAttribute(key, value)
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) = guard(key) {
        delegate.setByteArrayAttribute(key, value)
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) = guard(key) {
        delegate.setAnyValueAttribute(key, value)
    }

    private inline fun guard(key: String, write: () -> Unit) {
        if (!key.isUnderStateStem()) {
            write()
        }
    }
}
