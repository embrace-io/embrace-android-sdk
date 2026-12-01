package io.embrace.android.embracesdk.internal.config.instrumented.schema

/**
 * How app state is rendered in telemetry.
 *
 * The Gradle plugin selects a constant by name, so renaming one is a breaking change.
 */
enum class StateRendering {

    /** Associate state with the telemetry it applies to. */
    ASSOCIATION,

    /** Render state in full alongside the telemetry. */
    VERBOSE,
}
