package io.embrace.android.embracesdk.internal.otel.logs

import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * [log] with Embrace's limits applied: [removed] dropped and [written] set, as read and as exported through
 * [toLogRecordData]. What the app's own log processors set or remove goes to the record and to this view, so it
 * shows to them and to the processors after them, whatever the limits did to that key.
 */
internal class LimitedLogRecord(
    private val log: ReadWriteLogRecord,
    removed: Set<String>,
    written: Map<String, Any>,
) : ReadWriteLogRecord by log {

    private val removed = HashSet(removed)
    private val written = HashMap(written)

    override val attributes: Map<String, Any>
        get() = log.attributes.filterKeys { it !in removed } + written

    override fun toLogRecordData(): LogRecordData =
        LimitedLogRecordData(log.toLogRecordData(), removed, written)

    override fun setStringAttribute(key: String, value: String) {
        log.setStringAttribute(key, value)
        set(key, value)
    }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        log.setBooleanAttribute(key, value)
        set(key, value)
    }

    override fun setLongAttribute(key: String, value: Long) {
        log.setLongAttribute(key, value)
        set(key, value)
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        log.setDoubleAttribute(key, value)
        set(key, value)
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        log.setStringListAttribute(key, value)
        set(key, value)
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        log.setBooleanListAttribute(key, value)
        set(key, value)
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        log.setLongListAttribute(key, value)
        set(key, value)
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        log.setDoubleListAttribute(key, value)
        set(key, value)
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        log.setByteArrayAttribute(key, value)
        set(key, value)
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        log.setAnyValueAttribute(key, value)
        set(key, value)
    }

    override fun removeAttribute(key: String) {
        log.removeAttribute(key)
        written.remove(key)
        removed.add(key)
    }

    fun isViewOf(record: ReadWriteLogRecord): Boolean = record === log

    // kept here as well as on the record, which may refuse a key past OpenTelemetry's own limit
    private fun set(key: String, value: Any) {
        removed.remove(key)
        written[key] = value
    }
}
