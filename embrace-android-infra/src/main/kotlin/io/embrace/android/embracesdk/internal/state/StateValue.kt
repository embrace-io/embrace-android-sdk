package io.embrace.android.embracesdk.internal.state

/**
 * A state's value at a point in time: its text, already truncated to [MAX_STATE_VALUE_LENGTH], plus a flag marking values
 * the SDK produced itself.
 * Two values are the same only when both agree, so a generated placeholder and the same text given by the app differ.
 */
class StateValue(
    val text: String,
    val generated: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        other is StateValue && generated == other.generated && text == other.text

    override fun hashCode(): Int = 31 * text.hashCode() + generated.hashCode()

    override fun toString(): String = if (generated) "~$text" else text
}
