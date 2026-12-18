package io.embrace.android.embracesdk.internal.otel.payload

import io.opentelemetry.kotlin.attributes.AnyValue

/**
 * Matches what [AbstractCollection.toString] prints for a collection that contains itself.
 */
private const val CYCLE_PLACEHOLDER = "(this Collection)"

/**
 * Matches what [AbstractMap.toString] prints for a map that contains itself.
 */
private const val MAP_CYCLE_PLACEHOLDER = "(this Map)"

/**
 * Stringifies an OTel body or attribute value by content, rather than by its [AnyValue] wrapper or array identity.
 *
 * A collection or map that contains itself, directly or through nested ones, is stringified as a placeholder at the
 * point it recurs rather than recursing until the stack overflows.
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
    else -> arrayAsListOrNull()?.elementsToPayloadString(ancestors, this) ?: containerOrObjectToString(ancestors)
}

private fun Any.containerOrObjectToString(ancestors: List<Any>): String = when {
    !needsContentString(ancestors) -> toString()
    this is Collection<*> -> elementsToPayloadString(ancestors)
    this is Map<*, *> -> entriesToPayloadString(ancestors)
    else -> toString()
}

private fun Collection<*>.elementsToPayloadString(ancestors: List<Any>, source: Any = this): String {
    val path = ancestors.plusElement(source)
    return map { it?.toPayloadStringWithin(path) }.toString()
}

private fun Map<*, *>.entriesToPayloadString(ancestors: List<Any>): String {
    val path = ancestors.plusElement(this)
    return entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
        "${key?.toPayloadStringWithin(path)}=${value?.toPayloadStringWithin(path)}"
    }
}

/**
 * Whether toString() would print an array's identity or an [AnyValue] wrapper, or overflow the stack. Otherwise
 * toString() is used, as a map or collection such as a JSON object can define its own format.
 */
private fun Any?.needsContentString(ancestors: List<Any>): Boolean = when (this) {
    is AnyValue, is ByteArray -> true
    is Collection<*> -> ancestors.any { it === this } ||
        ancestors.plusElement(this).let { path -> any { it.needsContentString(path) } }
    is Map<*, *> -> ancestors.any { it === this } ||
        ancestors.plusElement(this).let { path -> any { it.key.needsContentString(path) || it.value.needsContentString(path) } }
    else -> this?.arrayAsListOrNull() != null
}

/**
 * Views an array as a list, or returns null if this is not an array. A [ByteArray] is excluded as it is a single value.
 */
internal fun Any.arrayAsListOrNull(): List<*>? = when (this) {
    is Array<*> -> asList()
    is IntArray -> asList()
    is LongArray -> asList()
    is DoubleArray -> asList()
    is FloatArray -> asList()
    is BooleanArray -> asList()
    is ShortArray -> asList()
    is CharArray -> asList()
    else -> null
}

private fun Any.toPayloadStringWithin(path: List<Any>): String? {
    val contents = when (this) {
        is AnyValue.ListValue -> value
        is AnyValue.MapValue -> value
        else -> this
    }
    return when {
        path.none { it === contents } -> toPayloadString(path)
        this is Map<*, *> -> MAP_CYCLE_PLACEHOLDER
        else -> CYCLE_PLACEHOLDER
    }
}
