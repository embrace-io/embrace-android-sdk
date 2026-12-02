package io.embrace.android.embracesdk.internal.state

/**
 * Cuts the text of state values and attribute keys to the lengths the SDK keeps, so the same cut is applied wherever a value is
 * judged, compared or written.
 */
object StateText {

    const val MAX_VALUE_LENGTH: Int = 2000
    const val MAX_KEY_LENGTH: Int = 1000
    private const val ELLIPSIS = "..."

    /**
     * Cuts a value or an attribute value longer than [MAX_VALUE_LENGTH] to its start followed by an ellipsis.
     */
    fun cutValue(value: String): String = cut(value, MAX_VALUE_LENGTH)

    /**
     * Cuts an attribute key longer than [MAX_KEY_LENGTH] to its start followed by an ellipsis.
     */
    fun cutKey(key: String): String = cut(key, MAX_KEY_LENGTH)

    private fun cut(text: String, max: Int): String {
        if (text.length <= max) {
            return text
        }
        var end = max - ELLIPSIS.length
        // never leave half of a surrogate pair at the end of the kept text
        if (Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end) + ELLIPSIS
    }
}
