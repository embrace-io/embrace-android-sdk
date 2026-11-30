package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.opentelemetry.kotlin.tracing.data.SpanData
import java.util.concurrent.ConcurrentHashMap

/**
 * Computes the per-state attributes shown on spans handed to app-registered processors and exporters when the detailed
 * rendering is selected.
 *
 * Nothing here is stored as span attributes. Values are resolved from the start and end sequence numbers on the span, which
 * keeps the two consistent. The snapshot from a span's start is retained until the span finishes, since the shared history
 * may have dropped it by then.
 */
internal class SpanStateValues(private val snapshots: StateSnapshotSource) {

    private val startedUnder = ConcurrentHashMap<String, StateSnapshot>()

    /**
     * Remembers the values [span] started under, if it carries the number of a snapshot that is still kept.
     */
    fun onStart(span: SpanData) {
        val number = span.attributes[StateAttributes.SEQ] as? Long ?: return
        val snapshot = snapshots.numbered(number) ?: return
        startedUnder[span.spanContext.spanId] = snapshot
    }

    /**
     * Drops the retained start snapshot for [spanId] once the span is finished or discarded.
     */
    fun release(spanId: String) {
        startedUnder.remove(spanId)
    }

    /**
     * Builds the state attributes for [span]: all values as of its start, plus the ones that had changed by its end. Returns
     * nothing when the span has no sequence numbers.
     */
    fun valuesOf(span: SpanData): Map<String, Any> {
        val attributes = span.attributes
        val start = startedUnder[span.spanContext.spanId]
        val end = (attributes[StateAttributes.END_SEQ] as? Long)?.let(snapshots::numbered)
        if (start == null && end == null) {
            return emptyMap()
        }
        val values = LinkedHashMap<String, Any>()
        if (start != null) {
            for (i in 0 until start.size) {
                val keys = start.keysAt(i)
                val value = start.valueAt(i)
                values[keys.value] = value.text
                if (value.generated) {
                    values[keys.valueType] = StateAttributes.SYSTEM_VALUE_TYPE
                }
            }
        }
        if (end != null) {
            for (i in 0 until end.size) {
                val keys = end.keysAt(i)
                val value = end.valueAt(i)
                if (start?.valueOf(keys.name) != value) {
                    values[keys.endValue] = value.text
                    if (value.generated) {
                        values[keys.endValueType] = StateAttributes.SYSTEM_VALUE_TYPE
                    }
                }
            }
        }
        return values
    }

    /**
     * How many spans have values held for them. For tests.
     */
    internal fun heldCount(): Int = startedUnder.size
}
