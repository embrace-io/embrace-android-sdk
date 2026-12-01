package io.embrace.android.embracesdk.spans

/**
 * Mutates a span that has started. Unlike [SpanStartDsl], events can be added.
 *
 * Attribute values keep their type for OTel exporters where OTel has a matching attribute type, but are sent to Embrace as a String.
 */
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
}
