package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot

/**
 * The state one span ran under, for the app's own processors and exporters where they are shown values: the snapshot
 * that held as the span started, and once the span has ended the one that held then.
 *
 * Both come from the same reads as the span's two sequence numbers, so the values shown never disagree with the
 * numbers. They are held beside the span rather than as attributes, so the Embrace payload never includes them.
 */
class SpanStateValues(private val start: StateSnapshot) {

    @Volatile
    var end: StateSnapshot? = null

    /**
     * [attributes] with every state's value at the start added and, if the span has ended, each value that had
     * changed by then.
     */
    fun addTo(attributes: Map<String, Any>): Map<String, Any> {
        val end = end
        if (start.size == 0 && (end == null || end.size == 0)) {
            return attributes
        }
        val shown = LinkedHashMap<String, Any>(attributes)
        for (index in 0 until start.size) {
            val declaration = start.declarationAt(index)
            if (start.isGeneratedAt(index)) {
                shown[declaration.valueTypeKey] = StateAttributes.VALUE_TYPE_SYSTEM
            }
            shown[declaration.valueKey] = start.valueAt(index)
        }
        if (end != null && end !== start) {
            addChanged(shown, end)
        }
        return shown
    }

    private fun addChanged(shown: MutableMap<String, Any>, end: StateSnapshot) {
        for (index in 0 until end.size) {
            // a state keeps its position once it has a value, so the same index is the same state
            val unchanged = index < start.size &&
                start.valueAt(index) == end.valueAt(index) &&
                start.isGeneratedAt(index) == end.isGeneratedAt(index)
            if (!unchanged) {
                val name = end.nameAt(index)
                if (end.isGeneratedAt(index)) {
                    shown[StateAttributes.END_VALUE_TYPE_PREFIX + name] = StateAttributes.VALUE_TYPE_SYSTEM
                }
                shown[StateAttributes.END_VALUE_PREFIX + name] = end.valueAt(index)
            }
        }
    }
}
