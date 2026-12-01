package io.embrace.android.embracesdk.internal.state

/**
 * One value of a state. The text is always held already cut to [StateText.MAX_VALUE_LENGTH], so two values are equal exactly
 * when they would be written the same way.
 *
 * [generated] marks a placeholder made up by the SDK that an app could also have reported as real text.
 */
class StateValue private constructor(
    val text: String,
    val generated: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is StateValue && other.generated == generated && other.text == text

    override fun hashCode(): Int = text.hashCode() * 31 + if (generated) 1 else 0

    override fun toString(): String = if (generated) "~$text" else text

    companion object {
        fun of(text: String, generated: Boolean = false): StateValue = StateValue(StateText.cutValue(text), generated)
    }
}
