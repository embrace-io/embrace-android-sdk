package io.embrace.android.embracesdk.spans

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.context.SpanContext

/**
 * Configures a span that has been created but not yet started. Attributes and links added here are visible to samplers.
 *
 * Attribute values keep their type for OTel exporters where OTel has a matching attribute type, but are sent to Embrace as a String.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface SpanStartDsl {

    /**
     * Set the given key-value pair as an attribute, replacing any existing value for [key]. Returns false if the attribute was
     * definitely not set.
     */
    public fun setAttribute(key: String, value: Any): Boolean

    /**
     * Equivalent to [setAttribute].
     */
    @Deprecated("Use setAttribute() instead.", ReplaceWith("setAttribute(key, value)"))
    public fun addAttribute(key: String, value: Any): Boolean = setAttribute(key, value)

    /**
     * Add a link to the span with the given [SpanContext] with the given attributes. An [EmbraceSpan] can be passed directly.
     * Returns false if the link was definitely not added.
     */
    public fun addLink(
        linkedSpanContext: SpanContext,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean
}
