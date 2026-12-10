package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * What one log gets beyond what is on its record: for Embrace's copy, when the log was logged and every state's
 * value packed into one attribute, and for the app's own receivers, a plain attribute for each state.
 *
 * All of the values come from one [snapshot], so they describe one moment.
 *
 * @param observedTimeNanos when the log was logged, for a log that was given another time, or null
 * @param snapshot the values the log is stamped with, or null where state is not journaled
 * @param staleNames the states whose value may not have been their last, on a log that concerns a dead process
 * @param stampRecord whether the record itself is stamped, for the app's own receivers
 */
internal class LogStamp(
    private val observedTimeNanos: String?,
    private val snapshot: StateSnapshot?,
    private val staleNames: Set<String>,
    private val stampRecord: Boolean,
) {

    /**
     * Whether Embrace's copy leaves out the record's attribute under [key]. Both are the SDK's to write: a value
     * found on the record was put there by the app.
     */
    fun leavesOut(key: String): Boolean =
        key == StateAttributes.OBSERVED_TIME || (snapshot != null && key.startsWith(StateAttributes.STEM))

    /**
     * Adds what Embrace's copy carries and the record does not.
     */
    fun addTo(embraceCopy: MutableList<Attribute>) {
        if (observedTimeNanos != null) {
            embraceCopy.add(Attribute(StateAttributes.OBSERVED_TIME, observedTimeNanos))
        }
        if (snapshot == null || snapshot.isEmpty()) {
            return
        }
        embraceCopy.add(Attribute(StateAttributes.SEQUENCE, snapshot.sequence.toString()))
        for (name in staleNames) {
            embraceCopy.add(Attribute(StateAttributes.STALE_PREFIX + name, true.toString()))
        }
        embraceCopy.add(Attribute(StateAttributes.PACKED, snapshot.packed()))
    }

    /**
     * Puts the plain form on [record], after removing whatever the app set under the SDK's stem. The number comes
     * first, then the marks, then each value with its type just before it, so that where the record's limit on
     * attributes cuts the stamp, no value is kept without its mark or its type.
     */
    fun stamp(record: ReadWriteLogRecord, attributes: Map<String, Any>) {
        if (!stampRecord || snapshot == null || attributes.containsKey(PrivateSpan.key)) {
            return
        }
        // collected first: the attributes may be a view of the record, which a removal changes. Most records have none
        var appWritten: MutableList<String>? = null
        for (key in attributes.keys) {
            if (key.startsWith(StateAttributes.STEM)) {
                (appWritten ?: ArrayList<String>().also { appWritten = it }).add(key)
            }
        }
        appWritten?.forEach(record::removeAttribute)
        if (snapshot.isEmpty()) {
            return
        }
        record.setLongAttribute(StateAttributes.SEQUENCE, snapshot.sequence)
        for (name in staleNames) {
            record.setBooleanAttribute(StateAttributes.STALE_PREFIX + name, true)
        }
        for (index in 0 until snapshot.size) {
            val keys = snapshot.keysAt(index)
            val value = snapshot.valueAt(index)
            if (value.generated) {
                record.setStringAttribute(keys.valueType, StateAttributes.GENERATED_VALUE_TYPE)
            }
            record.setStringAttribute(keys.value, value.text)
        }
    }
}
