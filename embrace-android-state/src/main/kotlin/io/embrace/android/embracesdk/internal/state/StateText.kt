package io.embrace.android.embracesdk.internal.state

/**
 * Length rules shared by everything that holds state text.
 */
object StateText {

    const val MAX_VALUE_LENGTH: Int = 2000
    const val MAX_KEY_LENGTH: Int = 1000
    private const val ELLIPSIS = "..."

    /**
     * Shortens [text] to at most [max] characters, replacing the tail with an ellipsis and never leaving the high half of a
     * surrogate pair as the last kept character.
     */
    fun cut(text: String, max: Int): String {
        if (text.length <= max) {
            return text
        }
        var keep = max - ELLIPSIS.length
        if (keep > 0 && Character.isHighSurrogate(text[keep - 1])) {
            keep -= 1
        }
        return text.substring(0, keep) + ELLIPSIS
    }

    fun cutValue(text: String): String = cut(text, MAX_VALUE_LENGTH)

    fun cutKey(text: String): String = cut(text, MAX_KEY_LENGTH)
}
