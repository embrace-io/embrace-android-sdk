package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Splits log export into two calls, one that stores the log for Embrace's payload and one that sends it to app exporters,
 * so each destination gets the state in its own representation.
 */
internal interface SplitLogRecordExporter {

    /**
     * Stores [log] for Embrace's payload with [embraceOnly] added to the stored copy alone. Returns whether it was stored.
     */
    fun store(log: LogRecordData, embraceOnly: List<Attribute>): Boolean

    /**
     * Hands [log], as it stands now, to the app's own log exporters and to nothing of Embrace's.
     */
    fun exportToAppExporters(log: LogRecordData)
}

/**
 * Adds the current state to each log when it is created, using one lock-free read of the latest snapshot. The state is
 * written in two forms. The copy stored for Embrace's payload gets a single packed attribute plus the sequence number as
 * a string. The log record itself, which is what the app's own processors and exporters see, gets one plain attribute per
 * state plus the sequence number as an integer. The plain form is only added when the app has a log consumer, and only
 * after Embrace's copy is stored, because a record can only be appended to.
 *
 * Logs that describe a different process are never given this process's state. A native crash log is given the state
 * its dead process recorded, if one was supplied to the [association]; the log for why the previous process exited gets
 * none.
 */
internal class LogStateStamper(
    private val association: StateAssociation,
    private val exporter: SplitLogRecordExporter,
) {

    private class StoredForm(val snapshot: StateSnapshot, val attributes: List<Attribute>)

    @Volatile
    private var lastStoredForm: StoredForm? = null

    fun export(log: ReadWriteLogRecord, attributes: Map<String, Any>) {
        val snapshot: StateSnapshot?
        var stale: List<String> = emptyList()
        when {
            attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value -> {
                val dead = association.takeDeadProcessStamp(attributes[EmbSessionAttributes.EMB_SESSION_PART_ID] as? String)
                snapshot = dead?.snapshot
                stale = dead?.staleStates ?: emptyList()
            }

            attributes[EmbType.System.Exit.key] == EmbType.System.Exit.value -> snapshot = null

            // a record that already carries the packed form is left as it is
            attributes.containsKey(StateAttributes.PACKED) -> snapshot = null

            else -> snapshot = association.snapshots.current()
        }
        val stamp = snapshot?.takeIf { !it.isEmpty() }

        if (!exporter.store(log, embraceOnly(log, attributes, stamp, stale))) {
            return
        }
        if (stamp != null && association.appReceivesLogs) {
            putPlainForm(log, attributes, stamp, stale)
        }
        exporter.exportToAppExporters(log)
    }

    private fun embraceOnly(
        log: ReadWriteLogRecord,
        attributes: Map<String, Any>,
        stamp: StateSnapshot?,
        stale: List<String>,
    ): List<Attribute> {
        val observed = log.observedTimestamp
        val logged = log.timestamp
        val loggedAtAnotherTime = observed != null && logged != null && observed != logged
        if (stamp == null && !loggedAtAnotherTime) {
            return emptyList()
        }
        val onlyTheStamp = !loggedAtAnotherTime && stale.isEmpty() && !attributes.containsKey(StateAttributes.SEQ)
        if (stamp != null && onlyTheStamp) {
            return storedForm(stamp)
        }
        val extra = ArrayList<Attribute>(stale.size + EMBRACE_ONLY_CAPACITY)
        if (stamp != null) {
            if (!attributes.containsKey(StateAttributes.SEQ)) {
                extra.add(Attribute(StateAttributes.SEQ, stamp.seq.toString()))
            }
            extra.add(Attribute(StateAttributes.PACKED, stamp.packed))
            for (name in stale) {
                extra.add(Attribute(StateAttributes.STALE_PREFIX + name, true.toString()))
            }
        }
        if (loggedAtAnotherTime && !attributes.containsKey(StateAttributes.OBSERVED_TIME_UNIX_NANO)) {
            extra.add(Attribute(StateAttributes.OBSERVED_TIME_UNIX_NANO, observed.toString()))
        }
        return extra
    }

    /**
     * The two attributes most logs get on their stored copy, made once for each snapshot and shared by every log stamped
     * from it.
     */
    private fun storedForm(stamp: StateSnapshot): List<Attribute> {
        val last = lastStoredForm
        if (last != null && last.snapshot === stamp) {
            return last.attributes
        }
        val attributes = listOf(
            Attribute(StateAttributes.SEQ, stamp.seq.toString()),
            Attribute(StateAttributes.PACKED, stamp.packed),
        )
        lastStoredForm = StoredForm(stamp, attributes)
        return attributes
    }

    /**
     * Appends the sequence number and then a plain attribute per state to the record, after its existing attributes. An
     * attribute the record already has is left as is.
     */
    private fun putPlainForm(
        log: ReadWriteLogRecord,
        attributes: Map<String, Any>,
        stamp: StateSnapshot,
        stale: List<String>,
    ) {
        if (!attributes.containsKey(StateAttributes.SEQ)) {
            log.setLongAttribute(StateAttributes.SEQ, stamp.seq)
        }
        for (i in 0 until stamp.size) {
            val keys = stamp.keys(i)
            val value = stamp.value(i)
            if (!attributes.containsKey(keys.value)) {
                log.setStringAttribute(keys.value, value.text)
                if (value.generated) {
                    log.setStringAttribute(keys.valueType, StateAttributes.VALUE_TYPE_SYSTEM)
                }
            }
        }
        for (name in stale) {
            log.setBooleanAttribute(StateAttributes.STALE_PREFIX + name, true)
        }
    }

    private companion object {
        const val EMBRACE_ONLY_CAPACITY = 3
    }
}
