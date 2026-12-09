package io.embrace.android.embracesdk.spans

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Mutates a span that has started. Unlike [SpanStartDsl], events can be added.
 *
 * Attribute values keep their type for OTel exporters where OTel has a matching attribute type, but are sent to Embrace as a String.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface SpanDsl : SpanStartDsl {

    /**
     * Add an event with the given [name]. If [timestampMs] is null, the current time will be used. Returns false if the event was
     * definitely not added.
     */
    public fun addEvent(
        name: String,
        timestampMs: Long? = null,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean

    /**
     * Record the given [exception] as an event at the current time, with the given [attributes]. Returns false if the event was
     * definitely not recorded.
     */
    public fun recordException(
        exception: Throwable,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean
}
