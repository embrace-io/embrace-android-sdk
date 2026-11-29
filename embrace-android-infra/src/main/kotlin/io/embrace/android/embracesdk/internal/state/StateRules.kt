package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Maximum length of a state value or of a change attribute's value; longer text is truncated.
 */
const val MAX_STATE_VALUE_LENGTH: Int = 2000

/**
 * Maximum length of a change attribute's key; longer keys are truncated.
 */
const val MAX_STATE_ATTRIBUTE_KEY_LENGTH: Int = 1000

/**
 * The most attribute keys a state may declare for its changes.
 */
const val MAX_STATE_ATTRIBUTE_KEYS: Int = 7

/**
 * Default per-state limit on journaled changes per session part, for states without a specific override.
 */
const val DEFAULT_STATE_CHANGE_LIMIT: Int = 100

/**
 * Maximum number of changes across all states that one session part's journal lists.
 */
const val GLOBAL_STATE_CHANGE_LIMIT: Int = 10_000

/**
 * How many recent snapshots are kept for placing a time.
 */
const val STATE_WINDOW_SIZE: Int = 64

/**
 * The most change events that wait to be emitted to the app's own log receivers.
 */
const val MAX_WAITING_STATE_EVENTS: Int = 1_000

private const val MAX_STATE_NAME_LENGTH = 100

/**
 * Truncates a state value or a change attribute value to [MAX_STATE_VALUE_LENGTH]. This runs before comparing against
 * the current value, so values that differ only beyond the length limit are treated as equal.
 */
fun cutStateValue(text: String): String = PropertyUtils.truncate(text, MAX_STATE_VALUE_LENGTH)

/**
 * Cuts the key of a change's own attribute.
 */
fun cutStateAttributeKey(key: String): String = PropertyUtils.truncate(key, MAX_STATE_ATTRIBUTE_KEY_LENGTH)

/**
 * Whether [name] may name a state: 1 to 100 characters, each a lower case letter a to z, a digit or a hyphen.
 */
fun isValidStateName(name: String): Boolean {
    if (name.isEmpty() || name.length > MAX_STATE_NAME_LENGTH) {
        return false
    }
    for (char in name) {
        if (char !in 'a'..'z' && char !in '0'..'9' && char != '-') {
            return false
        }
    }
    return true
}

/**
 * Whether [key] is one a change's own attributes may never use, because the SDK writes its own keys there.
 */
fun isReservedStateAttributeKey(key: String): Boolean =
    key == APP_STATE_STEM || key == LEGACY_STATE_STEM ||
        key.startsWith("$APP_STATE_STEM.") || key.startsWith("$LEGACY_STATE_STEM.")

private const val APP_STATE_STEM = "emb.app.state"
private const val LEGACY_STATE_STEM = "emb.state"
