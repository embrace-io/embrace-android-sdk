package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * One value of a state: its text, truncated to [MAX_VALUE_LENGTH], and whether the SDK generated it.
 *
 * Two values are equal when their truncated text and [system] flag match. Create values with [of], which truncates first.
 */
class StateValue private constructor(
    val text: String,
    val system: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is StateValue && other.system == system && other.text == text

    override fun hashCode(): Int = text.hashCode() * 31 + if (system) 1 else 0

    override fun toString(): String = if (system) "~$text" else text

    companion object {
        const val MAX_VALUE_LENGTH: Int = 2000

        fun of(text: String, system: Boolean = false): StateValue = StateValue(cutValue(text), system)
    }
}

/**
 * Truncates a state or attribute value longer than [StateValue.MAX_VALUE_LENGTH] to its first 1,997 characters plus `...`, without
 * splitting a surrogate pair.
 */
fun cutValue(text: String): String = PropertyUtils.truncate(text, StateValue.MAX_VALUE_LENGTH)

/**
 * Truncates an attribute key longer than [MAX_ATTRIBUTE_KEY_LENGTH] to its first 997 characters plus `...`.
 */
fun cutKey(key: String): String = PropertyUtils.truncate(key, MAX_ATTRIBUTE_KEY_LENGTH)

const val MAX_ATTRIBUTE_KEY_LENGTH: Int = 1000
