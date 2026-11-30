package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Cuts [text] to [limit] characters the way the SDK cuts any internal attribute value, so that a value is the same wherever it
 * ends up and two values that only differ past the limit compare as equal.
 */
fun cutStateText(text: String, limit: Int = MAX_STATE_VALUE_LENGTH): String = PropertyUtils.truncate(text, limit)

private const val MAX_STATE_NAME_LENGTH = 100

/**
 * Whether [name] can name a state: it ends up inside attribute keys and event names, so only lower case ASCII letters, digits and
 * hyphens are allowed, and its length is bounded.
 */
fun isValidStateName(name: String): Boolean {
    if (name.isEmpty() || name.length > MAX_STATE_NAME_LENGTH) {
        return false
    }
    for (c in name) {
        if (c !in 'a'..'z' && c !in '0'..'9' && c != '-') {
            return false
        }
    }
    return true
}
