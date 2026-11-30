package io.embrace.android.embracesdk.internal.config.instrumented.schema

/**
 * How app state is rendered for the OpenTelemetry processors and exporters an app registers itself.
 *
 * The Gradle plugin selects a constant by name, so renaming one is a breaking change.
 */
enum class AppStateRendering {

    /** Nothing was chosen: the rendering follows what the app registered to receive telemetry. */
    DEFAULT,

    /** Spans carry the numbers that place them among the state changes, and no values. */
    ASSOCIATION,

    /** Spans and change events also carry every state's value. */
    VERBOSE,
}
