package io.embrace.android.embracesdk.internal.otel.state.span

import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot

/**
 * The state readings one span was linked with: the snapshot that held at its start, and once it has ended the one that held
 * at its end. Whoever holds this sees the end reading appear when the span ends.
 */
class SpanStateLink(val start: StateSnapshot) {

    @Volatile
    var end: StateSnapshot? = null

    /**
     * Every state's value at the start, and for each state whose value at the end was another, that value too.
     */
    fun valueAttributes(): Map<String, Any> {
        val endSnapshot = end
        if (start.size == 0 && (endSnapshot == null || endSnapshot.size == 0)) {
            return emptyMap()
        }
        val attributes = LinkedHashMap<String, Any>()
        for (index in 0 until start.size) {
            val value = start.valueAt(index)
            attributes[start.valueKeyAt(index)] = value.text
            if (value.generated) {
                attributes[StateKeys.VALUE_TYPE_PREFIX + start.nameAt(index)] = StateKeys.SYSTEM_VALUE_TYPE
            }
        }
        if (endSnapshot != null && endSnapshot.sequence > start.sequence) {
            for (index in 0 until endSnapshot.size) {
                val name = endSnapshot.nameAt(index)
                val value = endSnapshot.valueAt(index)
                if (index >= start.size || start.valueAt(index) != value) {
                    attributes[StateKeys.END_VALUE_PREFIX + name] = value.text
                    if (value.generated) {
                        attributes[StateKeys.END_VALUE_TYPE_PREFIX + name] = StateKeys.SYSTEM_VALUE_TYPE
                    }
                }
            }
        }
        return attributes
    }

    /**
     * [attributes] with [valueAttributes] added, or [attributes] itself when there are none.
     */
    fun addValuesTo(attributes: Map<String, Any>): Map<String, Any> {
        val values = valueAttributes()
        return if (values.isEmpty()) attributes else attributes + values
    }
}
