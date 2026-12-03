package io.embrace.android.embracesdk.benchmark.state

/**
 * The two ways the SDK captures states, so that what one costs can be set beside the other.
 */
internal enum class StateCaptureMode {

    /** Every state's changes go through the one recorder, which numbers them and journals them. */
    RECORDER,

    /** One span per state per session part, with a span event per change. */
    SPAN_PER_STATE,
}
