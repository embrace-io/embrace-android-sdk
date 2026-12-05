package io.embrace.android.embracesdk.internal.state

/**
 * What an app's own exporters and processors are given of state.
 */
enum class StateRendering(val configValue: String) {

    /** Per-state log attributes, sequence numbers on spans, and change events to resolve them. */
    ASSOCIATION("association"),

    /** As [ASSOCIATION], plus state values on spans and change events. */
    VERBOSE("verbose"),
}
