package io.embrace.android.embracesdk.internal.state.journal

/**
 * A state value plus a flag for SDK-generated placeholders that could collide with app-provided text.
 */
data class StateValue(
    val name: String,
    val value: String,
    val generated: Boolean,
)
