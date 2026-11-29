package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks state values for each active span: those at the span's start and, once it is ending, those at its end. They
 * are exposed only to the app's span processors and exporters, not stored as span attributes, so the payload Embrace
 * builds never contains them. An entry is removed when its span ends, which means a span that never ends leaves one behind.
 */
internal class SpanStateValues {

    private class Entry(val start: StateSnapshot) {
        @Volatile
        var end: StateSnapshot? = null

        @Volatile
        var attributes: Map<String, Any>? = null
    }

    private val running = ConcurrentHashMap<String, Entry>()

    fun started(spanId: String, start: StateSnapshot) {
        running[spanId] = Entry(start)
    }

    fun ending(spanId: String, end: StateSnapshot) {
        val entry = running[spanId] ?: return
        entry.end = end
        entry.attributes = null
    }

    fun release(spanId: String) {
        running.remove(spanId)
    }

    /**
     * How many spans values are kept for.
     */
    fun size(): Int = running.size

    fun decorate(span: ReadWriteSpan): ReadWriteSpan {
        val extra = attributesOf(span.spanContext.spanId)
        return if (extra.isEmpty()) span else DecoratedReadWriteSpan(span, extra)
    }

    fun decorate(span: ReadableSpan): ReadableSpan {
        val extra = attributesOf(span.spanContext.spanId)
        return if (extra.isEmpty()) span else DecoratedReadableSpan(span, extra)
    }

    fun decorate(span: SpanData): SpanData {
        val extra = attributesOf(span.spanContext.spanId)
        return if (extra.isEmpty()) span else DecoratedSpanData(span, extra)
    }

    /**
     * The extra attributes for [spanId]: all state values at its start, plus any value that differs at its end. Empty if
     * nothing is tracked for the span.
     */
    private fun attributesOf(spanId: String): Map<String, Any> {
        val entry = running[spanId] ?: return emptyMap()
        entry.attributes?.let { return it }
        val start = entry.start
        val end = entry.end
        val built = LinkedHashMap<String, Any>()
        for (i in 0 until start.size) {
            val value = start.value(i)
            val keys = start.keys(i)
            built[keys.value] = value.text
            if (value.generated) {
                built[keys.valueType] = StateAttributes.VALUE_TYPE_SYSTEM
            }
        }
        if (end != null && end !== start) {
            for (i in 0 until end.size) {
                val value = end.value(i)
                val keys = end.keys(i)
                if (value != start.valueOf(keys.name)) {
                    built[keys.endValue] = value.text
                    if (value.generated) {
                        built[keys.endValueType] = StateAttributes.VALUE_TYPE_SYSTEM
                    }
                }
            }
        }
        entry.attributes = built
        return built
    }
}

internal fun mergedAttributes(own: Map<String, Any>, extra: Map<String, Any>): Map<String, Any> =
    LinkedHashMap<String, Any>(own.size + extra.size).apply {
        putAll(own)
        putAll(extra)
    }

private class DecoratedSpanData(
    private val delegate: SpanData,
    private val extra: Map<String, Any>,
) : SpanData by delegate {
    override val attributes: Map<String, Any> by lazy(LazyThreadSafetyMode.NONE) {
        mergedAttributes(delegate.attributes, extra)
    }
}

private class DecoratedReadableSpan(
    private val delegate: ReadableSpan,
    private val extra: Map<String, Any>,
) : ReadableSpan by delegate {
    override val attributes: Map<String, Any> get() = mergedAttributes(delegate.attributes, extra)

    override fun toSpanData(): SpanData = DecoratedSpanData(delegate.toSpanData(), extra)
}

/**
 * Shows the app's span processor the values beside the span's own attributes. Whatever the processor writes goes to the
 * real span.
 */
private class DecoratedReadWriteSpan(
    private val delegate: ReadWriteSpan,
    private val extra: Map<String, Any>,
) : ReadWriteSpan by delegate {
    override val attributes: Map<String, Any> get() = mergedAttributes(delegate.attributes, extra)

    override fun toSpanData(): SpanData = DecoratedSpanData(delegate.toSpanData(), extra)
}
