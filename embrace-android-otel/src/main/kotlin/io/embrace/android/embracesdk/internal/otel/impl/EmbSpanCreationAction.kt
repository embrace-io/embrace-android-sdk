package io.embrace.android.embracesdk.internal.otel.impl

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.SpanCreationAction

/**
 * Records the attributes and links set at span creation so they can be applied before the span starts.
 */
internal class EmbSpanCreationAction(
    private val errorHandler: ErrorHandler,
    private val container: EmbAttributesMutator = EmbAttributesMutator(LinkedHashMap()),
) : SpanCreationAction, AttributesMutator by container {

    private val links = mutableListOf<Pair<SpanContext, Map<String, Any>>>()

    // copying a caller-supplied list can throw
    override fun setBooleanListAttribute(key: String, value: List<Boolean>) = guard {
        container.setBooleanListAttribute(key, value)
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) = guard {
        container.setDoubleListAttribute(key, value)
    }

    override fun setLongListAttribute(key: String, value: List<Long>) = guard {
        container.setLongListAttribute(key, value)
    }

    override fun setStringListAttribute(key: String, value: List<String>) = guard {
        container.setStringListAttribute(key, value)
    }

    override fun addLink(spanContext: SpanContext, attributes: (AttributesMutator.() -> Unit)?) {
        val linkAttributes = EmbAttributesMutator()
        attributes?.invoke(linkAttributes)
        links.add(spanContext to linkAttributes.attributes)
    }

    fun applyTo(dsl: SpanStartDsl) {
        container.attributes.forEach { (key, value) -> dsl.setAttribute(key, value) }
        links.forEach { (context, attributes) -> dsl.addLink(context.toEmbraceSpanContext(), attributes) }
    }

    private inline fun guard(action: () -> Unit) =
        errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, action)
}
