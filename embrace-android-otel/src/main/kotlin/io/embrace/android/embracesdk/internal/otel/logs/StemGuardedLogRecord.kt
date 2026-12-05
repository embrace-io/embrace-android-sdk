package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.state.isUnderStateStem
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Wraps the record passed to app log processors under v2, silently ignoring writes and removals of `emb.app.state.` keys so the
 * SDK's stamp cannot be altered downstream.
 */
internal class StemGuardedLogRecord(private val delegate: ReadWriteLogRecord) : ReadWriteLogRecord by delegate {

    override fun setBooleanAttribute(key: String, value: Boolean) = guard(key) {
        delegate.setBooleanAttribute(key, value)
    }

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

    override fun removeAttribute(key: String) = guard(key) { delegate.removeAttribute(key) }

    private inline fun guard(key: String, write: () -> Unit) {
        if (!key.isUnderStateStem()) {
            write()
        }
    }
}
