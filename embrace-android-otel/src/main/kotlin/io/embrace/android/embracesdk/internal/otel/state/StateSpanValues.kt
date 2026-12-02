package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot

/**
 * The snapshots a span is linked by: [start], null when its start time is older than the snapshots the SDK keeps, and [end]
 * once it has stopped. Both the span's sequence attributes and its verbose values derive from these two snapshots.
 */
class StateSpanValues(val start: StateSnapshot?) {

    @Volatile
    var end: StateSnapshot? = null

    /**
     * The number the span started under, or 0 where it started before the first change or was not linked.
     */
    val startSeq: Long
        get() = start?.seq ?: 0

    /**
     * Attributes for the verbose span rendering: all values when the span started, plus those that had changed by its end.
     */
    fun verboseAttributes(): Map<String, Any> {
        val startSnapshot = start ?: return emptyMap()
        val attributes = LinkedHashMap<String, Any>()
        startSnapshot.plain.forEach { (key, value) -> attributes[key] = value }
        val endSnapshot = end ?: return attributes
        if (endSnapshot.seq <= startSnapshot.seq) {
            return attributes
        }
        endSnapshot.entries.forEach { entry ->
            val before = startSnapshot.entry(entry.name)
            if (before == null || before.value != entry.value || before.generated != entry.generated) {
                if (entry.generated) {
                    attributes[StateAttributeKeys.END_VALUE_TYPE_PREFIX + entry.name] = StateAttributeKeys.SYSTEM_VALUE_TYPE
                }
                attributes[StateAttributeKeys.END_VALUE_PREFIX + entry.name] = entry.value
            }
        }
        return attributes
    }
}
