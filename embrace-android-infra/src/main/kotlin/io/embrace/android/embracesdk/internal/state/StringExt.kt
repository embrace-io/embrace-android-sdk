package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * This text cut to the length a state's value keeps, without splitting a surrogate pair.
 */
fun String.cutStateValue(): String = PropertyUtils.truncate(this, StateLimits.MAX_VALUE_LENGTH)

/**
 * This text cut to the length an attribute key of a change keeps, without splitting a surrogate pair.
 */
fun String.cutStateKey(): String = PropertyUtils.truncate(this, StateLimits.MAX_KEY_LENGTH)

/**
 * Whether this text can name a state: 1 to [StateLimits.MAX_NAME_LENGTH] characters of lower case letters, digits and hyphens.
 */
fun String.isValidStateName(): Boolean =
    length in 1..StateLimits.MAX_NAME_LENGTH && all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

/**
 * True for a key reserved to the SDK: the v2 or v1 state prefix, a key beneath either, or either prefix written with or without its
 * trailing dot.
 */
fun String.isReservedStateKey(): Boolean = isUnderStem(StateAttributes.STEM) || isUnderStem(StateAttributes.V1_STEM)

/**
 * True when an app-set attribute with this key is dropped from logs and spans.
 */
fun String.isUnderStateStem(): Boolean = startsWith(StateAttributes.STEM)

private fun String.isUnderStem(stem: String): Boolean = startsWith(stem) || length == stem.length - 1 && stem.startsWith(this)
