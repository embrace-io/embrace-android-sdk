package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateValidation
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Wrapper handed to external [io.opentelemetry.kotlin.logging.export.LogRecordProcessor]s when
 * journal-backed state capture is active.
 *
 * Refuses writes and removals under the reserved `emb.app.state.` stem across every attribute
 * mutator on [ReadWriteLogRecord], while forwarding all other mutations to [delegate].
 */
internal class StateProtectedReadWriteLogRecord(
    private val delegate: ReadWriteLogRecord,
) : ReadWriteLogRecord by delegate {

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

    override fun removeAttribute(key: String) {
        if (!StateValidation.isReservedAppStateAttributeKey(key)) {
            delegate.removeAttribute(key)
        }
    }
}
