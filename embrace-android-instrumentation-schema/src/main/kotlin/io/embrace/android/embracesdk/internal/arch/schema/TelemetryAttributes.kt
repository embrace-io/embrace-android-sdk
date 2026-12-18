package io.embrace.android.embracesdk.internal.arch.schema

import io.embrace.android.embracesdk.internal.arch.isBlankish

/**
 * Object that aggregates various attributes and returns a [Map] that represents the values at the current state
 */
class TelemetryAttributes(
    private val customAttributes: Map<String, Any>? = null,
) {
    private val map: MutableMap<String, String> = mutableMapOf()

    /**
     * Return a snapshot of the current values of the attributes set on this as a [Map]. Schema keys will always overwrite any previous
     * entries set on the object.
     */
    fun snapshot(): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        customAttributes?.let { result.putAll(it) }

        result.putAll(map)

        return result
    }

    fun setAttribute(key: String, value: String, keepBlankishValues: Boolean = true) {
        if (keepBlankishValues || !value.isBlankish()) {
            map[key] = value
        }
    }

    fun getAttribute(key: String): String? = map[key]

    /**
     * The keys of the attributes passed in as custom attributes, in their order, leaving out any a schema key
     * overwrites.
     */
    fun customAttributeKeys(): Set<String> {
        val keys = customAttributes?.keys ?: return emptySet()
        return if (keys.none(map::containsKey)) keys else keys.filterTo(LinkedHashSet()) { it !in map }
    }
}
