package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import java.util.concurrent.ConcurrentHashMap

/**
 * What the OpenTelemetry pipeline needs to link logs and spans to the app's state at that time. It is created at SDK
 * start when state is journaled, and the rendering exposed to app-level processors and exporters is then fixed.
 */
class StateAssociation(
    /**
     * Where a log or a span reads every state's value, with no lock.
     */
    val snapshots: StateSnapshotSource,

    /**
     * Whether the app added a log record processor or exporter of its own.
     */
    val appReceivesLogs: Boolean,

    /**
     * Whether the app added a span processor or exporter of its own.
     */
    val appReceivesSpans: Boolean,

    /**
     * Whether the app's own span and log receivers are shown every state's value where Embrace's payload carries only
     * sequence numbers.
     */
    val verbose: Boolean,
) {

    /**
     * The values each running span started under, kept only where something of the app's is shown them.
     */
    internal val spanValues: SpanStateValues? = if (verbose && appReceivesSpans) SpanStateValues() else null

    private val startingSnapshot = ThreadLocal<Array<StateSnapshot?>>()
    private val deadProcessStamps = ConcurrentHashMap<String, DeadProcessStateStamp>()

    /**
     * Places a span that starts at [timeMs], and holds the result for the span processor to write onto the span while
     * the span is being made on this thread. Returns the number the span starts under: [UNLINKED] if the time is older
     * than every snapshot kept, and 0 if no state had a value yet.
     */
    internal fun beginSpanStart(timeMs: Long): Long {
        val snapshot = snapshots.at(timeMs)
        cell()[0] = snapshot
        return snapshot?.seq ?: UNLINKED
    }

    /**
     * Lets go of what [beginSpanStart] held, once the span has been made.
     */
    internal fun endSpanStart() {
        cell()[0] = null
    }

    /**
     * Writes the number a span starts under onto [span], as the span processor's first act for it.
     */
    internal fun onSpanStart(span: ReadWriteSpan) {
        val snapshot = cell()[0] ?: return
        if (snapshot.seq > 0) {
            span.setLongAttribute(StateAttributes.SEQ, snapshot.seq)
        }
        spanValues?.started(span.spanContext.spanId, snapshot)
    }

    /**
     * Looks up the sequence number for [endTimeMs] for a span that started at [startSeq], and sets it as the end sequence
     * attribute on [span] while the span is still writable. It is only set if it exceeds [startSeq].
     */
    internal fun onSpanEnding(span: Span, spanId: String?, startSeq: Long, endTimeMs: Long) {
        if (startSeq == UNLINKED) {
            return
        }
        val end = snapshots.at(endTimeMs) ?: return
        if (end.seq > startSeq) {
            span.setLongAttribute(StateAttributes.END_SEQ, end.seq)
        }
        if (spanId != null) {
            spanValues?.ending(spanId, end)
        }
    }

    /**
     * Discards the tracked state of a span that will never end.
     */
    internal fun onSpanDiscarded(spanId: String?) {
        if (spanId != null) {
            spanValues?.release(spanId)
        }
    }

    /**
     * Gives the log about a native crash in the session part [sessionPartId] the state its dead process recorded. The
     * stamp is used once, by that log, and by no other.
     */
    fun stampNativeCrashOf(sessionPartId: String, stamp: DeadProcessStateStamp) {
        deadProcessStamps[sessionPartId] = stamp
    }

    /**
     * Withdraws a stamp given for [sessionPartId] that no log took.
     */
    fun clearNativeCrashStamp(sessionPartId: String) {
        deadProcessStamps.remove(sessionPartId)
    }

    internal fun takeDeadProcessStamp(sessionPartId: String?): DeadProcessStateStamp? =
        sessionPartId?.let(deadProcessStamps::remove)

    private fun cell(): Array<StateSnapshot?> =
        startingSnapshot.get() ?: arrayOfNulls<StateSnapshot>(1).also(startingSnapshot::set)

    companion object {

        /**
         * The start number of a span whose start time was older than every snapshot kept. Such a span carries no number
         * at its start and none at its end.
         */
        const val UNLINKED: Long = -1L
    }
}

/**
 * The state a process that has died recorded, for the one log the next launch writes about how it died: every state's
 * last listed value under the highest number its journal held, and the states whose value may not have been their last.
 */
class DeadProcessStateStamp(
    val snapshot: StateSnapshot,
    val staleStates: List<String>,
)
