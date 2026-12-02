package io.embrace.android.embracesdk.internal.state

/**
 * How state reaches an app's own exporters.
 */
enum class StateRendering {
    /** Spans carry their two numbers only, and each change reaches log receivers as an event. */
    ASSOCIATION,

    /** Spans handed to exporters also carry the values they started and ended under. */
    VERBOSE,
}
