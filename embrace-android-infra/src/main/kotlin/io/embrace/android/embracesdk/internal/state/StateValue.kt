package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Longest text a state value or the value of a change attribute may have.
 */
const val STATE_VALUE_MAX_LENGTH: Int = 2000

/**
 * Longest key a change attribute may have.
 */
const val STATE_ATTRIBUTE_KEY_MAX_LENGTH: Int = 1000

/**
 * Most attribute keys a state can declare for its changes.
 */
const val STATE_MAX_ATTRIBUTE_KEYS: Int = 7

/**
 * Shortens [text] to the value length limit. Text within the limit is returned as is.
 */
fun limitStateValue(text: String): String = PropertyUtils.truncate(text, STATE_VALUE_MAX_LENGTH)

/**
 * Shortens [key] to the attribute key length limit. A key within the limit is returned as is.
 */
fun limitStateAttributeKey(key: String): String = PropertyUtils.truncate(key, STATE_ATTRIBUTE_KEY_MAX_LENGTH)

/**
 * What a state holds at one time: its text, already within the length limit, and whether the SDK invented it rather than
 * observing it from the app. Two values are equal only when both parts match.
 */
class StateValue private constructor(
    val text: String,
    val generated: Boolean,
) {

    override fun equals(other: Any?): Boolean =
        this === other || (other is StateValue && other.generated == generated && other.text == text)

    override fun hashCode(): Int = text.hashCode() * 31 + generated.hashCode()

    override fun toString(): String = if (generated) "~$text" else text

    companion object {

        /**
         * Creates a value from [text], shortening it first when it is over the length limit.
         */
        fun of(text: String, generated: Boolean = false): StateValue = StateValue(limitStateValue(text), generated)
    }
}
