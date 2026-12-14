package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.opentelemetry.kotlin.attributes.AnyValue

/**
 * Converts an attribute value into one that is safe to retain until export, so that holding the attribute neither
 * keeps the caller's object alive nor exports changes the caller makes after setting it.
 *
 * Immutable scalars are kept as they are. A [ByteArray] is copied. A list of values [setTypedAttribute] exports
 * typed is copied, as is an [AnyValue] tree. A value of any other type is converted to its [toPayloadString].
 */
fun Any.toAttributeValue(): Any = when (this) {
    is String, is Boolean, is Int, is Long, is Float, is Double -> this
    is ByteArray -> copyOf()
    is AnyValue -> toRetainedAnyValue()
    is List<*> -> toAttributeListValue()
    else -> toPayloadString().orEmpty()
}

/**
 * Applies [toAttributeValue] to every value, skipping entries with a null key or value that Java callers might
 * pass despite the signature.
 */
fun Map<String, Any>.toAttributeValues(): Map<String, Any> {
    val result = LinkedHashMap<String, Any>(size)
    entries.forEach { entry ->
        val key: String? = entry.key
        val value: Any? = entry.value
        if (key != null && value != null) {
            result[key] = value.toAttributeValue()
        }
    }
    return result
}

private fun List<*>.toAttributeListValue(): Any = when {
    all { it is String } -> toList()
    all { it is Boolean } -> toList()
    all { it is Long || it is Int } -> toList()
    all { it is Double || it is Float } -> toList()
    all { it is ByteArray } -> map { (it as ByteArray).copyOf() }
    all { it is AnyValue } -> map { (it as AnyValue).toRetainedAnyValue() }
    else -> toPayloadString().orEmpty()
}

private fun AnyValue.toRetainedAnyValue(): AnyValue = when (this) {
    is AnyValue.BytesValue -> AnyValue.BytesValue(value.copyOf())
    is AnyValue.ListValue -> AnyValue.ListValue(value.map { it.toRetainedAnyValue() })
    is AnyValue.MapValue -> AnyValue.MapValue(value.mapValues { it.value.toRetainedAnyValue() })
    else -> this
}
