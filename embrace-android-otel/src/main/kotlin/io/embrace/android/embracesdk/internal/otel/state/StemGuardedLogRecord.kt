package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * The view of a log record that app-registered processors receive. All writes pass through to the wrapped record
 * except one under the stem the SDK stamps state with, which is dropped: the next receiver of the record must find
 * the state attributes as the SDK wrote them.
 */
internal class StemGuardedLogRecord(
    private val delegate: ReadWriteLogRecord,
) : ReadWriteLogRecord by delegate {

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

    override fun removeAttribute(key: String) {
        if (isOpen(key)) {
            delegate.removeAttribute(key)
        }
    }

    private fun isOpen(key: String): Boolean = !key.startsWith(StateAttributes.STEM)
}
