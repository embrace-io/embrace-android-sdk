package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValues
import io.embrace.android.embracesdk.internal.otel.spans.toExceptionEventAttributes
import io.embrace.android.embracesdk.spans.SpanDsl

/**
 * Collects the attributes and events a [SpanDsl] action adds to a child span of the startup or UI load trace. Those traces
 * don't support links on child spans, so links are rejected.
 */
internal class ChildSpanDataCollector(
    private val clock: Clock,
    private val exceptionEventName: String,
) : SpanDsl {

    val attributes: MutableMap<String, Any> = mutableMapOf()
    val events: MutableList<SpanEvent> = mutableListOf()

    override fun setAttribute(key: String, value: Any): Boolean {
        attributes[key] = value.toAttributeValue()
        return true
    }

    override fun addLink(linkedSpanContext: SpanContext, attributes: Map<String, Any>): Boolean = false

    override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean {
        events.add(SpanEventImpl(name, (timestampMs ?: clock.now()).millisToNanos(), attributes.toAttributeValues()))
        return true
    }

    override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean =
        addEvent(exceptionEventName, null, attributes + exception.toExceptionEventAttributes())
}
