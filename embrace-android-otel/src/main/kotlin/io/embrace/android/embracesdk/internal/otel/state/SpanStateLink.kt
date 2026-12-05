package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * The state one span ran under, kept so that each state's value can be shown on the span to an app's own processors
 * and exporters. Nothing of it is written on the span itself.
 *
 * A running span holds its link until it ends or is discarded. After that the link lives only for as long as
 * something the app was handed still shows it.
 *
 * @param start what every state's value was as the span started
 */
class SpanStateLink(private val start: StateSnapshot) {

    /**
     * What every state's value was as the span ended, or null while it runs and where its end could not be placed.
     */
    @Volatile
    var end: StateSnapshot? = null

    /**
     * A span's [attributes] with what the span shows of state added last, so that nothing else under the same key
     * stands: the start snapshot's values and, for an ended span, end values for states whose value had moved
     * by then.
     */
    fun shownWith(attributes: Map<String, Any>): Map<String, Any> = LinkedHashMap(attributes).also(::addValuesTo)

    private fun addValuesTo(attributes: MutableMap<String, Any>) {
        for (index in 0 until start.size) {
            val keys = start.keysAt(index)
            val value = start.valueAt(index)
            if (value.generated) {
                attributes[keys.valueType] = StateAttributes.GENERATED_VALUE_TYPE
            }
            attributes[keys.value] = value.text
        }
        val end = end ?: return
        for (index in 0 until end.size) {
            val keys = end.keysAt(index)
            val value = end.valueAt(index)
            if (value.differsFrom(startValueOf(index, keys.name))) {
                if (value.generated) {
                    attributes[keys.endValueType] = StateAttributes.GENERATED_VALUE_TYPE
                }
                attributes[keys.endValue] = value.text
            }
        }
    }

    /**
     * The value at the start of the state that is at [index] at the end. A later snapshot lists the states of an
     * earlier one first and in the same order, so the state is nearly always at the same place in both.
     */
    private fun startValueOf(index: Int, name: String): StateValue? =
        if (index < start.size && start.keysAt(index).name == name) start.valueAt(index) else start.valueOf(name)

    private fun StateValue.differsFrom(earlier: StateValue?): Boolean =
        earlier == null || (earlier !== this && (earlier.text != text || earlier.generated != generated))
}
