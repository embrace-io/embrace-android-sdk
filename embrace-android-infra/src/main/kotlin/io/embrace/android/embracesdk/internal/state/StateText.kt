package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * The limits and text rules every state value, name and attribute follows.
 */
object StateText {

    /**
     * Maximum length of a state value or a change attribute value.
     */
    const val MAX_VALUE_LENGTH: Int = 2000

    /**
     * The longest the key of a change's own attribute may be.
     */
    const val MAX_KEY_LENGTH: Int = 1000

    /**
     * The longest a state's name may be.
     */
    const val MAX_NAME_LENGTH: Int = 100

    private const val ESCAPED = ";=~\\"

    /**
     * Cuts [value] to [MAX_VALUE_LENGTH], never inside a surrogate pair.
     */
    fun cutValue(value: String): String = PropertyUtils.truncate(value, MAX_VALUE_LENGTH)

    /**
     * Cuts [key] to [MAX_KEY_LENGTH], never inside a surrogate pair.
     */
    fun cutKey(key: String): String = PropertyUtils.truncate(key, MAX_KEY_LENGTH)

    /**
     * Whether [name] may name a state: 1 to [MAX_NAME_LENGTH] characters of a to z, 0 to 9 and hyphens.
     */
    fun isValidName(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_NAME_LENGTH) {
            return false
        }
        for (c in name) {
            if (c !in 'a'..'z' && c !in '0'..'9' && c != '-') {
                return false
            }
        }
        return true
    }

    /**
     * Appends [text] to [sb], with a backslash before each character that the packed form uses as a separator.
     */
    fun appendEscaped(sb: StringBuilder, text: String) {
        for (c in text) {
            if (ESCAPED.indexOf(c) >= 0) {
                sb.append('\\')
            }
            sb.append(c)
        }
    }
}
