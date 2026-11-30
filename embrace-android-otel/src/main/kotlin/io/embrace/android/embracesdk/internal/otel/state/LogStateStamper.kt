package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamps
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Decides the app state attributes for a log record. There are two shapes: a single packed attribute that goes into the
 * copy persisted for the Embrace payload, and per-state attributes set on the record seen by app-registered receivers.
 */
internal class LogStateStamper(
    private val snapshots: StateSnapshotSource,
    private val deadProcessStamps: DeadProcessStateStamps,

    /**
     * Whether the app registered anything that receives log records. Nothing is put on the record itself otherwise.
     */
    private val hasLogReceivers: Boolean,
) {

    /**
     * What to stamp the record whose attributes are [attributes] with. Everything in a stamp comes from one read, so it
     * describes a single moment.
     */
    fun stampFor(attributes: Map<String, Any>): LogStateStamp? = when {
        // records describing an earlier process must not pick up values from the current one
        attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value -> {
            val partId = attributes[EmbSessionAttributes.EMB_SESSION_PART_ID] as? String
            partId?.let(deadProcessStamps::take)?.let(LogStateStamp::OfDeadProcess)
        }
        attributes[EmbType.System.Exit.key] == EmbType.System.Exit.value -> null
        else -> snapshots.current().takeUnless(StateSnapshot::isEmpty)?.let(LogStateStamp::OfSnapshot)
    }

    /**
     * Appends [stamp] in packed shape to [payloadOnly]. Those attributes exist only on the persisted copy.
     */
    fun addPackedForm(stamp: LogStateStamp, payloadOnly: MutableList<Attribute>) {
        when (stamp) {
            is LogStateStamp.OfSnapshot -> {
                payloadOnly.add(Attribute(StateAttributes.PACKED, stamp.snapshot.packed))
                payloadOnly.add(Attribute(StateAttributes.SEQ, stamp.snapshot.sequenceText))
            }
            is LogStateStamp.OfDeadProcess -> {
                payloadOnly.add(Attribute(StateAttributes.PACKED, stamp.stamp.packed))
                payloadOnly.add(Attribute(StateAttributes.SEQ, stamp.stamp.sequence.toString()))
                for (name in stamp.stamp.staleNames) {
                    payloadOnly.add(Attribute(StateAttributes.STALE_PREFIX + name, StateAttributes.TRUE))
                }
            }
        }
    }

    /**
     * Sets [stamp] as per-state attributes on [log] when the app has log receivers. Attributes the app set under the reserved
     * prefix are overwritten with an empty value beforehand, because the record API offers no removal.
     */
    fun addPlainForm(stamp: LogStateStamp?, log: ReadWriteLogRecord) {
        if (!hasLogReceivers) {
            return
        }
        for (key in log.attributes.keys) {
            if (StateAttributes.isUnderStem(key)) {
                log.setStringAttribute(key, "")
            }
        }
        when (stamp) {
            is LogStateStamp.OfSnapshot -> {
                val snapshot = stamp.snapshot
                log.setLongAttribute(StateAttributes.SEQ, snapshot.sequence)
                for (i in 0 until snapshot.size) {
                    val keys = snapshot.keysAt(i)
                    val value = snapshot.valueAt(i)
                    log.setStringAttribute(keys.value, value.text)
                    if (value.generated) {
                        log.setStringAttribute(keys.valueType, StateAttributes.SYSTEM_VALUE_TYPE)
                    }
                }
            }
            is LogStateStamp.OfDeadProcess -> addPlainForm(stamp.stamp, log)
            null -> Unit
        }
    }

    private fun addPlainForm(stamp: DeadProcessStateStamp, log: ReadWriteLogRecord) {
        log.setLongAttribute(StateAttributes.SEQ, stamp.sequence)
        for (i in stamp.names.indices) {
            val name = stamp.names[i]
            val value = stamp.values[i]
            log.setStringAttribute(StateAttributes.VALUE_PREFIX + name, value.text)
            if (value.generated) {
                log.setStringAttribute(StateAttributes.VALUE_TYPE_PREFIX + name, StateAttributes.SYSTEM_VALUE_TYPE)
            }
        }
        for (name in stamp.staleNames) {
            log.setBooleanAttribute(StateAttributes.STALE_PREFIX + name, true)
        }
    }
}

/**
 * The state a log record is stamped with.
 */
internal sealed class LogStateStamp {
    class OfSnapshot(val snapshot: StateSnapshot) : LogStateStamp()
    class OfDeadProcess(val stamp: DeadProcessStateStamp) : LogStateStamp()
}
