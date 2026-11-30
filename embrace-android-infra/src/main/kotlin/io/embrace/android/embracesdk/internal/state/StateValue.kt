package io.embrace.android.embracesdk.internal.state

/**
 * A state's value. [generated] flags placeholders invented by the SDK where an app-supplied value could look identical.
 */
class StateValue(
    val text: String,
    val generated: Boolean = false,
) {
    fun sameAs(text: String, generated: Boolean): Boolean = this.generated == generated && this.text == text

    override fun equals(other: Any?): Boolean = other is StateValue && sameAs(other.text, other.generated)

    override fun hashCode(): Int = text.hashCode() * 31 + generated.hashCode()

    override fun toString(): String = if (generated) "~$text" else text
}

/**
 * The longest value a state or one of a change's attributes can have, in characters. Anything longer is cut by [cutStateText].
 */
const val MAX_STATE_VALUE_LENGTH: Int = 2000

/**
 * The longest key one of a change's attributes can have, in characters.
 */
const val MAX_STATE_ATTRIBUTE_KEY_LENGTH: Int = 1000

/**
 * The most attribute keys a state can declare for its changes.
 */
const val MAX_STATE_ATTRIBUTE_KEYS: Int = 7
