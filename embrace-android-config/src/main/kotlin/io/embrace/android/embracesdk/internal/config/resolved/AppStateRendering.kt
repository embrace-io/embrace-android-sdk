package io.embrace.android.embracesdk.internal.config.resolved

/**
 * What the app's own OpenTelemetry processors and exporters are given of state.
 */
enum class AppStateRendering(val configValue: String) {

    /**
     * Spans hold only their start and end sequence numbers, without values; every change is emitted as a separate log event.
     */
    ASSOCIATION("association"),

    /**
     * As [ASSOCIATION], with every state's value also shown on each span and on each change event.
     */
    VERBOSE("verbose"),
    ;

    companion object {

        /**
         * The rendering the app chose in its config file, or null if it chose none.
         */
        fun fromConfig(value: String): AppStateRendering? = entries.find { it.configValue == value }

        /**
         * The rendering used when the app configured none: [ASSOCIATION] if it registered any log consumer, because the
         * change log events let that consumer look up what a span's sequence numbers refer to, and [VERBOSE] if it
         * registered only span consumers.
         */
        fun defaultFor(receivesLogs: Boolean): AppStateRendering = if (receivesLogs) ASSOCIATION else VERBOSE
    }
}

/**
 * Whether state changes are given sequence numbers and written to a per-session-part journal. This requires state
 * capture to be enabled and multi-file session part persistence, because the journal is stored as its own file.
 */
fun EmbraceConfig.isAppStateEnabled(): Boolean =
    appState.enabled && autoDataCapture.stateCaptureEnabled && persistence.multiFileEnabled
