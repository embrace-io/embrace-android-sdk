package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateValidation
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan

/**
 * Wrapper handed to external [io.opentelemetry.kotlin.tracing.export.SpanProcessor]s whenever a span
 * can be written to or carries verbose state attributes.
 *
 * Refuses writes under the reserved `emb.app.state.` stem across all attribute setters, and when
 * [stateHolder] is non-null exposes the span's verbose state values without writing them onto the
 * underlying span.
 */
internal class StateProtectedReadWriteSpan(
    private val delegate: ReadWriteSpan,
    private val stateHolder: SpanStateHolder?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any>
        get() {
            val base = delegate.attributes
            val holder = stateHolder ?: return base
            val extra = holder.currentVerboseAttributes()
            if (extra.isEmpty()) {
                return base
            }
            return LinkedHashMap<String, Any>(base.size + extra.size).apply {
                putAll(base)
                putAll(extra)
            }
        }

    override fun toSpanData(): SpanData {
        val base = delegate.toSpanData()
        val holder = stateHolder ?: return base
        val extra = holder.currentVerboseAttributes()
        if (extra.isEmpty()) {
            return base
        }
        return VerboseSpanData(base, extra)
    }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.setAnyValueAttribute(key, value)
        }
    }
}
