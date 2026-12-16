package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.internal.otel.payload.arrayAsListOrNull
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.opentelemetry.kotlin.attributes.AnyValue
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Converts an attribute value into one that is safe to retain until export, so that holding the attribute neither
 * keeps the caller's object alive nor exports changes the caller makes after setting it.
 *
 * Immutable scalars are kept as they are. A [ByteArray] is copied, as is an [AnyValue] tree and a list whose items share
 * a type. Any other array is treated as a list. Everything else is converted by [toStringAttributeValue].
 */
fun Any.toAttributeValue(): Any = when (this) {
    is String, is Boolean -> this
    is Byte, is Short, is Int, is Long, is Float, is Double, is BigDecimal, is BigInteger -> this
    is ByteArray -> copyOf()
    is AnyValue -> toRetainedAnyValue(emptyList())
    is List<*> -> toAttributeListValue(this)
    else -> arrayAsListOrNull()?.toAttributeListValue(this) ?: toStringAttributeValue()
}

/**
 * Embrace's own rule, rather than a gap in opentelemetry-kotlin: maps, sets and lists of mixed types are sent as strings.
 */
private fun Any.toStringAttributeValue(): String = toPayloadString().orEmpty()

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

/**
 * Converts the elements of [source], which is either this list or the array it is a view of.
 */
private fun List<*>.toAttributeListValue(source: Any): Any = when {
    all { it is String } -> toList()
    all { it is Boolean } -> toList()
    all { it is Long || it is Int || it is Short || it is Byte } -> toList()
    all { it is Double || it is Float } -> toList()
    all { it is ByteArray } -> map { (it as ByteArray).copyOf() }
    all { it is AnyValue } -> map { (it as AnyValue).toRetainedAnyValue(listOf(source)) }
    else -> source.toStringAttributeValue()
}

/**
 * Copies an [AnyValue] tree, replacing a list or map that is already one of its own [ancestors] with
 * [AnyValue.NullValue].
 */
private fun AnyValue.toRetainedAnyValue(ancestors: List<Any>): AnyValue = when (this) {
    is AnyValue.BytesValue -> AnyValue.BytesValue(value.copyOf())
    is AnyValue.ListValue -> retainUnlessRepeated(value, ancestors) { path ->
        AnyValue.ListValue(value.map { it.toRetainedAnyValue(path) })
    }
    is AnyValue.MapValue -> retainUnlessRepeated(value, ancestors) { path ->
        AnyValue.MapValue(value.mapValues { it.value.toRetainedAnyValue(path) })
    }
    else -> this
}

private inline fun retainUnlessRepeated(contents: Any, ancestors: List<Any>, copy: (path: List<Any>) -> AnyValue): AnyValue =
    if (ancestors.any { it === contents }) AnyValue.NullValue else copy(ancestors.plusElement(contents))
