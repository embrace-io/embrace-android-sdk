package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSource
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Verbose-rendering values for a span: every state's value at its start, and each value that is different at its end. They are
 * only added to what app-supplied processors and exporters receive, and never written on the span itself.
 *
 * The start snapshot is kept until the span is released, so a span that never ends holds on to it.
 */
class StateSpanDecoration(private val stateSource: StateSource) {

    private val startSnapshots = ConcurrentHashMap<String, StateSnapshot>()

    /**
     * Keeps the snapshot in effect at [span]'s start. A span that starts before the retained history gets no values.
     */
    fun onSpanStarted(span: ReadableSpan) {
        val snapshot = stateSource.snapshotAt(TimeUnit.NANOSECONDS.toMillis(span.startTimestamp)) ?: return
        startSnapshots[span.spanContext.spanId] = snapshot
    }

    fun onSpanReleased(span: ReadableSpan) {
        startSnapshots.remove(span.spanContext.spanId)
    }

    /**
     * The extra attributes for [span], at its start or once it has an end.
     */
    fun valuesFor(span: SpanData): Map<String, Any> {
        val start = startSnapshots[span.spanContext.spanId] ?: return emptyMap()
        val values = LinkedHashMap<String, Any>()
        for (i in 0 until start.size) {
            val value = start.valueAt(i)
            values[StateNames.VALUE_PREFIX + start.nameAt(i)] = value.text
            if (value.system) values[StateNames.VALUE_TYPE_PREFIX + start.nameAt(i)] = StateNames.SYSTEM
        }
        val endNanos = span.endTimestamp ?: return values
        val end = stateSource.snapshotAt(TimeUnit.NANOSECONDS.toMillis(endNanos)) ?: return values
        if (end.seq <= start.seq) return values
        for (i in 0 until end.size) {
            val name = end.nameAt(i)
            val value = end.valueAt(i)
            if (start.valueOf(name) != value) {
                values[StateNames.END_VALUE_PREFIX + name] = value.text
                if (value.system) values[StateNames.END_VALUE_TYPE_PREFIX + name] = StateNames.SYSTEM
            }
        }
        return values
    }

    fun decorate(span: SpanData): SpanData {
        val values = valuesFor(span)
        return if (values.isEmpty()) span else DecoratedSpanData(span, values)
    }

    /**
     * Wraps an app-supplied span processor so the spans it receives, on start, ending and end, include the values. Writes made to
     * the wrapped span go to the real span.
     */
    fun wrap(processor: SpanProcessor): SpanProcessor = DecoratingSpanProcessor(processor, this)

    /**
     * Returns the processor that drops a span's kept snapshot. It must run after every processor that reads it.
     */
    fun releaseProcessor(): SpanProcessor = ReleaseProcessor(this)
}

private class DecoratedSpanData(
    private val delegate: SpanData,
    private val extra: Map<String, Any>,
) : SpanData by delegate {
    override val attributes: Map<String, Any> get() = delegate.attributes + extra
}

private class DecoratedReadWriteSpan(
    private val delegate: ReadWriteSpan,
    private val decoration: StateSpanDecoration,
) : ReadWriteSpan by delegate {
    override val attributes: Map<String, Any> get() = delegate.attributes + decoration.valuesFor(delegate)
    override fun toSpanData(): SpanData = decoration.decorate(delegate.toSpanData())
}

private class DecoratedReadableSpan(
    private val delegate: ReadableSpan,
    private val decoration: StateSpanDecoration,
) : ReadableSpan by delegate {
    override val attributes: Map<String, Any> get() = delegate.attributes + decoration.valuesFor(delegate)
    override fun toSpanData(): SpanData = decoration.decorate(delegate.toSpanData())
}

private class DecoratingSpanProcessor(
    private val delegate: SpanProcessor,
    private val decoration: StateSpanDecoration,
) : SpanProcessor by delegate {
    override fun onStart(span: ReadWriteSpan, parentContext: Context) =
        delegate.onStart(DecoratedReadWriteSpan(span, decoration), parentContext)

    override fun onEnding(span: ReadWriteSpan) = delegate.onEnding(DecoratedReadWriteSpan(span, decoration))

    override fun onEnd(span: ReadableSpan) = delegate.onEnd(DecoratedReadableSpan(span, decoration))
}

private class ReleaseProcessor(private val decoration: StateSpanDecoration) : SpanProcessor {
    override fun onStart(span: ReadWriteSpan, parentContext: Context) = Unit
    override fun onEnding(span: ReadWriteSpan) = Unit
    override fun onEnd(span: ReadableSpan) = decoration.onSpanReleased(span)
    override fun isStartRequired(): Boolean = false
    override fun isOnEndingRequired(): Boolean = false
    override fun isEndRequired(): Boolean = true
    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
