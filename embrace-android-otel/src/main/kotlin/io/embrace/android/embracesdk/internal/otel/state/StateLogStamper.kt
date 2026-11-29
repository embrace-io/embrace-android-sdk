package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * The state attributes for a log. [embraceAdded] is added to the copy stored for Embrace's payload and [embraceRemoved] is
 * removed from it. [applyToRecord] sets the plain attributes on the record itself, after the stored copy is made.
 */
class StateLogStamp(
    val embraceAdded: Map<String, String>,
    val embraceRemoved: Set<String>,
    val applyToRecord: (ReadWriteLogRecord) -> Unit,
)

/**
 * Stamps a log with state on the emitting thread, from a single read of the current snapshot and without locking.
 */
class StateLogStamper(private val config: StateExportConfig) {

    fun stamp(log: ReadWriteLogRecord): StateLogStamp? {
        val attributes = log.attributes
        val observed = observedTime(log)
        val type = attributes[EmbType.System.NativeCrash.key]
        val stamp = when {
            // a log about another process must not get this process's state
            type == EmbType.System.NativeCrash.value -> deadProcessStamp(attributes)
            type == EmbType.System.Exit.value -> null
            // leave a record alone if it already has the packed form or a sequence number
            attributes.containsKey(StateNames.PACKED) || attributes.containsKey(StateNames.SEQ) -> null
            else -> liveStamp(config.stateSource.current())
        }
        if (observed == null) {
            return stamp
        }
        return StateLogStamp(
            embraceAdded = (stamp?.embraceAdded ?: emptyMap()) + observed,
            embraceRemoved = stamp?.embraceRemoved ?: emptySet(),
            applyToRecord = stamp?.applyToRecord ?: {},
        )
    }

    /**
     * The stamp for this process's state: packed form and number for Embrace's payload, and plain form and number on the record
     * if the app has a log processor or exporter. Returns null if no state has a value yet.
     */
    private fun liveStamp(snapshot: StateSnapshot): StateLogStamp? {
        if (snapshot.isEmpty()) {
            return null
        }
        val embrace = mapOf(StateNames.PACKED to snapshot.packed, StateNames.SEQ to snapshot.seq.toString())
        return StateLogStamp(embrace, emptySet()) { record ->
            if (config.appHasLogReceiver) {
                record.setLongAttribute(StateNames.SEQ, snapshot.seq)
                snapshot.plain.forEach { (key, value) -> record.setStringAttribute(key, value) }
            }
        }
    }

    /**
     * A native crash log arrives with the dead process's values as plain attributes. The stored copy gets them packed. The record
     * keeps the plain form, with the number as a long and each stale marker as a boolean.
     */
    private fun deadProcessStamp(attributes: Map<String, Any>): StateLogStamp? {
        val names = attributes.keys.filter {
            it.startsWith(StateNames.VALUE_PREFIX)
        }.map { it.removePrefix(StateNames.VALUE_PREFIX) }
        if (names.isEmpty()) {
            return null
        }
        val entries = names.map { name ->
            val text = attributes[StateNames.VALUE_PREFIX + name]?.toString().orEmpty()
            name to StateValue.of(text, attributes[StateNames.VALUE_TYPE_PREFIX + name] == StateNames.SYSTEM)
        }
        val seq = attributes[StateNames.SEQ]?.toString()?.toLongOrNull() ?: 0
        val packed = StateSnapshot.of(seq, entries).packed
        val removed = names.flatMapTo(HashSet()) { listOf(StateNames.VALUE_PREFIX + it, StateNames.VALUE_TYPE_PREFIX + it) }
        val stale = attributes.keys.filter { it.startsWith(StateNames.STALE_PREFIX) }
        return StateLogStamp(mapOf(StateNames.PACKED to packed), removed) { record ->
            record.setLongAttribute(StateNames.SEQ, seq)
            stale.forEach { record.setBooleanAttribute(it, true) }
        }
    }

    /**
     * If the log's timestamp differs from its observed time, the stored copy also carries the observed time.
     */
    private fun observedTime(log: ReadWriteLogRecord): Pair<String, String>? {
        val observed = log.observedTimestamp ?: return null
        val time = log.timestamp ?: return null
        return if (observed != time) StateNames.OBSERVED_TIME to observed.toString() else null
    }
}
