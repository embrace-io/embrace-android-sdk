package io.embrace.android.embracesdk.internal.otel.state.log

import io.embrace.android.embracesdk.internal.otel.state.OtelStateSupport
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.isReservedStateKey
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

internal class RecordedLogStateStamper(private val support: OtelStateSupport) : LogStateStamper {

    // only the SDK can set the mark, so an attribute never decides which snapshot a record gets
    override fun snapshotFor(mark: LogMark?): StateSnapshot? {
        val snapshot = if (mark?.aboutEarlierProcess == true) mark.deadProcessState?.values else support.recorder.current()
        return snapshot?.takeIf { it.sequence > 0 && it.size > 0 }
    }

    override fun hasReservedKeys(attributes: Map<String, Any>): Boolean = attributes.keys.any(String::isReservedStateKey)

    override fun dropsFromSdkCopy(key: String): Boolean = key.isReservedStateKey()

    override fun stampForApp(log: ReadWriteLogRecord, snapshot: StateSnapshot?, staleNames: List<String>) {
        if (!support.receivesLogs) {
            return
        }
        for (key in log.attributes.keys.filter(String::isReservedStateKey)) {
            log.removeAttribute(key)
        }
        if (snapshot == null) {
            return
        }
        // a record keeps a limited number of attributes and drops the ones set last, so a stale flag and a value's type are
        // each set before the value they qualify
        log.setLongAttribute(StateKeys.SEQUENCE, snapshot.sequence)
        for (name in staleNames) {
            log.setBooleanAttribute(StateKeys.STALE_PREFIX + name, true)
        }
        for (index in 0 until snapshot.size) {
            val value = snapshot.valueAt(index)
            if (value.generated) {
                log.setStringAttribute(StateKeys.VALUE_TYPE_PREFIX + snapshot.nameAt(index), StateKeys.SYSTEM_VALUE_TYPE)
            }
            log.setStringAttribute(snapshot.valueKeyAt(index), value.text)
        }
    }
}
