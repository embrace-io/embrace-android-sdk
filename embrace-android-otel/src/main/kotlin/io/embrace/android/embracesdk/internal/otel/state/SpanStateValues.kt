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
 * keeps the two consistent. What a span started under is held from its start, and what it ended under is settled as it ends,
 * since the shared history may have dropped either by the time somebody reads them.
 */
internal class SpanStateValues(private val snapshots: StateSnapshotSource) {

    private val running = ConcurrentHashMap<String, SpanStateView>()

    /**
     * Begins keeping the state values of [span]. Those it started under are fixed here, if it carries the number of a snapshot
     * that is still held. Those it ends under are fixed later, and a span can come to have them without having the first.
     */
    fun onStart(span: SpanData) {
        val number = span.attributes[StateAttributes.SEQ] as? Long
        running[span.spanContext.spanId] = SpanStateView(snapshots, number?.let(snapshots::numbered))
    }

    /**
     * The view of [span]'s state values. It is the one kept for the span while it runs, so every object that shows the span
     * shares it, and it stays good for as long as any of them is held. A span that nothing is kept for gets a view of its own.
     */
    fun viewOf(span: SpanData): SpanStateView = running[span.spanContext.spanId] ?: SpanStateView(snapshots, null)

    /**
     * Settles what [span] ended under and stops tracking it. Views already handed out go on working.
     */
    fun onEnd(span: SpanData) {
        running.remove(span.spanContext.spanId)?.settleEnd(span.attributes)
    }

    /**
     * Stops tracking the span with [spanId], which was discarded and so will never be seen to end.
     */
    fun release(spanId: String) {
        running.remove(spanId)
    }

    /**
     * Builds the state attributes for [span]: all values as of its start, plus the ones that had changed by its end. Returns
     * nothing when the span has no sequence numbers.
     */
    fun valuesOf(span: SpanData): Map<String, Any> = viewOf(span).shownWith(span.attributes)
}

/**
 * The state values of one span: those it started under, and, once it has an end number, those it ended under. The end is looked
 * up once and then kept here, so that it can still be shown long after the shared history has moved on.
 */
internal class SpanStateView(
    private val snapshots: StateSnapshotSource,
    private val start: StateSnapshot?,
) {

    @Volatile
    private var end: StateSnapshot? = null

    /**
     * Fixes the values the span ended under from the end number in [attributes], if there is one and it has not been done.
     */
    fun settleEnd(attributes: Map<String, Any>): StateSnapshot? {
        end?.let { return it }
        val number = attributes[StateAttributes.END_SEQ] as? Long ?: return null
        return snapshots.numbered(number)?.also { end = it }
    }

    /**
     * Fixes the values [span] ended under, unless that has been done, in which case the span is not read at all.
     */
    fun settleEndOf(span: SpanData) {
        if (end == null) {
            settleEnd(span.attributes)
        }
    }

    /**
     * The attributes to show beside a span's own [attributes].
     */
    fun shownWith(attributes: Map<String, Any>): Map<String, Any> {
        val endedUnder = settleEnd(attributes)
        if (start == null && endedUnder == null) {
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
        if (endedUnder != null) {
            for (i in 0 until endedUnder.size) {
                val keys = endedUnder.keysAt(i)
                val value = endedUnder.valueAt(i)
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
     * A span's own [attributes] with its state values beside them.
     */
    fun beside(attributes: Map<String, Any>): Map<String, Any> {
        val shown = shownWith(attributes)
        return if (shown.isEmpty()) attributes else attributes + shown
    }

    /**
     * [span] with its state values beside its own attributes.
     */
    fun beside(span: SpanData): SpanData {
        val shown = shownWith(span.attributes)
        return if (shown.isEmpty()) span else StateShowingSpanData(span, shown)
    }
}
