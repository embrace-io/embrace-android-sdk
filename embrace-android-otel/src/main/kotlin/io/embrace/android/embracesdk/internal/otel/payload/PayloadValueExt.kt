package io.embrace.android.embracesdk.internal.otel.payload

import io.opentelemetry.kotlin.attributes.AnyValue

/**
 * Matches what [AbstractCollection.toString] prints for a collection that contains itself.
 */
private const val CYCLE_PLACEHOLDER = "(this Collection)"

/**
 * Stringifies an OTel body or attribute value by content, rather than by its [AnyValue] wrapper or array identity.
 *
 * A list that contains itself, directly or through nested lists, is stringified as [CYCLE_PLACEHOLDER] at the point it
 * recurs rather than recursing until the stack overflows.
 */
fun Any.toPayloadString(): String? = toPayloadString(emptyList())

private fun Any.toPayloadString(ancestors: List<Any>): String? = when (this) {
    AnyValue.NullValue -> null
    is AnyValue.StringValue -> value
    is AnyValue.BoolValue -> value.toString()
    is AnyValue.LongValue -> value.toString()
    is AnyValue.DoubleValue -> value.toString()
    is AnyValue.BytesValue -> value.contentToString()
    is AnyValue.ListValue -> value.elementsToPayloadString(ancestors)
    is AnyValue.MapValue -> {
        val path = ancestors.plusElement(value)
        value.mapValues { it.value.toPayloadStringWithin(path) }.toString()
    }
    is ByteArray -> contentToString()
    is List<*> -> elementsToPayloadString(ancestors)
    else -> toString()
}

private fun List<*>.elementsToPayloadString(ancestors: List<Any>): String {
    val path = ancestors.plusElement(this)
    return map { it?.toPayloadStringWithin(path) }.toString()
}

private fun Any.toPayloadStringWithin(path: List<Any>): String? {
    val contents = when (this) {
        is AnyValue.ListValue -> value
        is AnyValue.MapValue -> value
        else -> this
    }
    return if (path.any { it === contents }) CYCLE_PLACEHOLDER else toPayloadString(path)
}
