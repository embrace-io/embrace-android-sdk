package io.embrace.android.embracesdk.spans

import io.embrace.android.embracesdk.annotation.InternalApi
import io.opentelemetry.kotlin.tracing.SpanContext

/**
 * Configures a span that has been created but not yet started. Attributes and links added here are visible to samplers.
 *
 * Attribute values keep their type for OTel exporters where OTel has a matching attribute type, but are sent to Embrace as a String.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface SpanStartDsl {

    /**
     * Add the given key-value pair as an attribute. Returns false if the attribute was definitely not added.
     */
    public fun addAttribute(key: String, value: Any): Boolean

    /**
     * Add a link to the given [EmbraceSpan] with the given attributes. Returns false if the link was definitely not added.
     */
    public fun addLink(
        linkedSpan: EmbraceSpan,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean

    /**
     * Add a link to the span with the given [SpanContext] with the given attributes. Returns false if the link was definitely not added.
     */
    public fun addLink(
        linkedSpanContext: SpanContext,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean
}
