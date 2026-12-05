package io.embrace.android.embracesdk.internal.state

/**
 * A state value: truncated text plus a flag for SDK-generated placeholders.
 *
 * Equality covers both text and [generated], so an SDK placeholder never equals an app-reported value with identical text.
 */
data class StateValue(
    val text: String,
    val generated: Boolean,
)
