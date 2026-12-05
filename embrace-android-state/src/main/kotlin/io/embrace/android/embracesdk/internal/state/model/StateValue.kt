package io.embrace.android.embracesdk.internal.state.model

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * One value of a state: its text, and whether the SDK made the text up where an app could have given the same one.
 *
 * Only [of] makes one, so every value is already cut to [MAX_LENGTH] and two values can be compared as they are.
 */
class StateValue private constructor(
    val text: String,
    val generated: Boolean,
) {

    override fun equals(other: Any?): Boolean =
        this === other || (other is StateValue && generated == other.generated && text == other.text)

    override fun hashCode(): Int = 31 * text.hashCode() + generated.hashCode()

    override fun toString(): String = if (generated) "$text (generated)" else text

    companion object {
        const val MAX_LENGTH: Int = 2000

        fun of(text: String, generated: Boolean): StateValue =
            StateValue(PropertyUtils.truncate(text, MAX_LENGTH), generated)
    }
}
