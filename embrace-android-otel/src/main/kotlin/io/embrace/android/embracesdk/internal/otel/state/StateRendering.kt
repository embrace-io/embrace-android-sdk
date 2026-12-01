package io.embrace.android.embracesdk.internal.otel.state

/**
 * How much state the app's own OpenTelemetry processors and exporters are given.
 */
enum class StateRendering(val configValue: String) {

    /**
     * Logs carry every state's value, spans carry the two numbers, and each listed change is replayed as an event.
     */
    ASSOCIATION("association"),

    /**
     * As [ASSOCIATION], and spans and change events also show every state's value.
     */
    VERBOSE("verbose"),
    ;

    companion object {

        /**
         * Null when there is no external receiver. Otherwise the entry whose [configValue] equals [configured], and failing
         * that [ASSOCIATION] with a log receiver or [VERBOSE] with span receivers only.
         */
        fun resolve(configured: String?, receivesLogs: Boolean, receivesSpans: Boolean): StateRendering? = when {
            !receivesLogs && !receivesSpans -> null
            else -> entries.firstOrNull { it.configValue == configured } ?: if (receivesLogs) ASSOCIATION else VERBOSE
        }
    }
}
