package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan

/**
 * Verbose values for one span: the full snapshot from its start (the same read that produced the start sequence) and, after it ends,
 * the values that changed by then.
 */
internal class VerboseSpanEntry(private val start: StateSnapshot) {

    @Volatile
    private var end: StateSnapshot? = null

    @Volatile
    private var view: StateSpanView? = null

    /** Sets the snapshot read as the span ended, in the same reading as its end number. */
    fun ended(snapshot: StateSnapshot?) {
        end = snapshot
    }

    /**
     * The view an app's processors are handed for [span] for its whole life, made the first time one is asked for.
     */
    fun viewOf(span: ReadWriteSpan): StateSpanView = view ?: synchronized(this) {
        view ?: StateSpanView(span, this).also { view = it }
    }

    /**
     * The attributes the values add: each state's value and value type at the start, and the end value and its type for each state
     * whose value at the end differed from its value at the start.
     */
    fun values(): Map<String, Any> {
        val values = LinkedHashMap<String, Any>()
        start.forEachPlainAttribute { key, value -> values[key] = value }
        val atEnd = end ?: return values
        for (index in 0 until atEnd.size) {
            val name = atEnd.nameAt(index)
            val value = atEnd.valueAt(index)
            if (start.valueOf(name) != value) {
                if (value.generated) {
                    values[StateAttributes.END_VALUE_TYPE_PREFIX + name] = StateAttributes.VALUE_TYPE_SYSTEM
                }
                values[StateAttributes.END_VALUE_PREFIX + name] = value.text
            }
        }
        return values
    }
}
