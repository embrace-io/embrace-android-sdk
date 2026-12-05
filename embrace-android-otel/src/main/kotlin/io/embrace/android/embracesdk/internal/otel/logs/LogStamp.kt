package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.isUnderStateStem
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * What one log carries beyond what was set on it: the attributes added to Embrace's copy, the keys left out of that copy, and the
 * plain form of the state put on the record itself for an app's own receivers.
 */
class LogStamp internal constructor(
    private val additions: List<Attribute>,
    private val omitStem: Boolean,
    private val omitObservedTime: Boolean,
    private val plainSnapshot: StateSnapshot?,
    private val staleNames: Set<String>,
) {

    /** The attributes added to Embrace's copy of the log, after its own. */
    fun additions(): List<Attribute> = additions

    /** True when [key] must not be written to the copy stored for Embrace. */
    fun omits(key: String): Boolean =
        omitObservedTime && key == LogAttributeKeys.OBSERVED_TIME || omitStem && key.isUnderStateStem()

    /**
     * Puts the plain form on [log], where it is handed to an app's receivers: an attribute an app set under the stem is removed first,
     * then the number, the stale marks, and each state's value with its value type just before it.
     */
    fun writeOnRecord(log: ReadWriteLogRecord) {
        val snapshot = plainSnapshot ?: return
        if (omitStem) {
            log.attributes.keys.filter(String::isUnderStateStem).forEach(log::removeAttribute)
        }
        if (snapshot.isEmpty) {
            return
        }
        log.setLongAttribute(StateAttributes.SEQ, snapshot.seq)
        for (name in staleNames) {
            log.setBooleanAttribute(StateAttributes.STALE_PREFIX + name, true)
        }
        snapshot.forEachPlainAttribute(log::setStringAttribute)
    }
}
