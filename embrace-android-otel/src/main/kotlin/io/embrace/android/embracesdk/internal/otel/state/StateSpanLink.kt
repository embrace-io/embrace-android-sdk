package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshotReader
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import java.util.concurrent.ConcurrentHashMap

/**
 * Span side of state capture v2. Start and end sequence numbers are looked up in [reader]'s history by timestamp, and app span
 * processors receive a wrapper that ignores `emb.app.state.` writes.
 *
 * When [verbose], wrappers and exported copies also expose start values and changed end values. Start values are retained per
 * in-flight span and released on end or discard, so a span that is never ended retains them indefinitely.
 */
class StateSpanLink(
    val reader: StateSnapshotReader,
    val verbose: Boolean,
) {

    private val entries = ConcurrentHashMap<String, VerboseSpanEntry>()

    /**
     * The context a span is started under so that an app's processor, handed it with the span as the span starts, finds the values it
     * started under.
     */
    fun startContext(parentContext: Context, start: StateSnapshot): Context = parentContext.set(START_KEY, start)

    /** Keeps [start] as the values of the running span [spanId], where none are kept for it yet. */
    fun started(spanId: String, start: StateSnapshot) {
        entries.putIfAbsent(spanId, VerboseSpanEntry(start))
    }

    /** Gives the running span [spanId] the snapshot [end] read as it ended, before it ends. */
    fun ending(spanId: String, end: StateSnapshot?) {
        entries[spanId]?.ended(end)
    }

    /** Lets go of what is kept for [spanId], once it has ended or been discarded. */
    fun release(spanId: String) {
        entries.remove(spanId)
    }

    /** What an app's processor is handed as [span] starts under [parentContext]. */
    fun viewAtStart(span: ReadWriteSpan, parentContext: Context): ReadWriteSpan {
        if (!verbose) {
            return StateSpanView(span, null)
        }
        val start = parentContext.get(START_KEY) ?: return StateSpanView(span, null)
        val spanId = span.spanContext.spanId
        val entry = entries[spanId] ?: VerboseSpanEntry(start).let { entries.putIfAbsent(spanId, it) ?: it }
        return entry.viewOf(span)
    }

    /** Wrapper passed to app processors in onEnding, while [span] is still writable. */
    fun viewWhileEnding(span: ReadWriteSpan): ReadWriteSpan =
        entryOf(span)?.viewOf(span) ?: StateSpanView(span, null)

    /** What an app's processor is handed once [span] has ended: a view where it shows values, and otherwise the span itself. */
    fun viewEnded(span: ReadableSpan): ReadableSpan {
        val entry = (span as? ReadWriteSpan)?.let(::entryOf) ?: return span
        return entry.viewOf(span)
    }

    /** What an app's exporters are handed of [spans]: each with its values added, in the verbose rendering. */
    fun forExporters(spans: List<SpanData>): List<SpanData> {
        if (!verbose) {
            return spans
        }
        return spans.map { span -> entries[span.spanContext.spanId]?.let { VerboseSpanData(span, it.values()) } ?: span }
    }

    private fun entryOf(span: ReadWriteSpan): VerboseSpanEntry? = if (verbose) entries[span.spanContext.spanId] else null

    private companion object {
        val START_KEY: ContextKey<StateSnapshot> = createContextKey("embrace-state-span-start")
    }
}
