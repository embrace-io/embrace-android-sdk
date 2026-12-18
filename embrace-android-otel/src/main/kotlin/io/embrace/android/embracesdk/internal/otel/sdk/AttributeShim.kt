package io.embrace.android.embracesdk.internal.otel.sdk

import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.attributes.setAttributes

/**
 * Sets each attribute so that it reaches OTel exporters typed. See [setTypedAttribute].
 */
fun AttributesMutator.setTypedAttributes(attributes: Map<String, Any>) {
    attributes.forEach { (key, value) -> setTypedAttribute(key, value) }
}

/**
 * Sets a value returned by [toAttributeValue] via opentelemetry-kotlin's [setAttributes], which picks its OTel type.
 * Everything else here is a temporary workaround for a value [setAttributes] gets wrong.
 */
fun AttributesMutator.setTypedAttribute(key: String, value: Any) {
    val input = value.unwrapAnyValue().widenFloats().stringifyOtherNumbers()
    if (!setDoubles(key, input)) {
        // Shim: only a whole map can be set. https://github.com/open-telemetry/opentelemetry-kotlin/issues/1912
        setAttributes(mapOf(key to input))
    }
}

// Shim: whole doubles become longs. https://github.com/open-telemetry/opentelemetry-kotlin/issues/1912
@Suppress("UNCHECKED_CAST")
private fun AttributesMutator.setDoubles(key: String, value: Any): Boolean {
    when {
        value is Double -> setDoubleAttribute(key, value)
        value is List<*> && value.isNotEmpty() && value.all {
            it is Double
        } -> setDoubleListAttribute(key, value as List<Double>)
        else -> return false
    }
    return true
}

// Shim: 1.1f becomes 1.100000023841858. https://github.com/open-telemetry/opentelemetry-kotlin/issues/1912
private fun Any.widenFloats(): Any = when {
    this is Float -> toPayloadDouble()
    this is List<*> && any { it is Float } -> map { if (it is Float) it.toPayloadDouble() else it }
    else -> this
}

private fun Float.toPayloadDouble(): Double = toString().toDouble()

// Shim: BigDecimal and BigInteger lose digits. https://github.com/open-telemetry/opentelemetry-kotlin/issues/1912
private fun Any.stringifyOtherNumbers(): Any = when (this) {
    is Byte, is Short, is Int, is Long, is Float, is Double -> this
    is Number -> toString()
    else -> this
}

// Shim: simple AnyValues stay wrapped. https://github.com/open-telemetry/opentelemetry-kotlin/issues/1912
private fun Any.unwrapAnyValue(): Any = when (this) {
    is AnyValue.StringValue -> value
    is AnyValue.BoolValue -> value
    is AnyValue.LongValue -> value
    is AnyValue.DoubleValue -> value
    is AnyValue.BytesValue -> value
    else -> this
}
