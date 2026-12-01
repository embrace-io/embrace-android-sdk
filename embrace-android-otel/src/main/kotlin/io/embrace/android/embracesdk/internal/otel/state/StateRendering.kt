package io.embrace.android.embracesdk.internal.otel.state

/**
 * How much state the app's own OpenTelemetry processors and exporters are given.
 *
 * @param configValue the string the app configures this rendering with
 * @param showsValues whether spans and change events show every state's value, and not just the numbers
 */
enum class StateRendering(val configValue: String, val showsValues: Boolean) {

    /**
     * Logs carry every state's value, spans carry the two numbers, and each listed change is replayed as an event.
     */
    ASSOCIATION("association", showsValues = false),

    /**
     * As [ASSOCIATION], and spans and change events also show every state's value.
     */
    VERBOSE("verbose", showsValues = true),
    ;

    companion object {

        /**
         * Null when there is no external receiver. Otherwise the entry whose [configValue] equals [configured], and failing
         * that [ASSOCIATION] with a log receiver or [VERBOSE] with span receivers only.
         */
        fun resolve(configured: String?, receivesLogs: Boolean, receivesSpans: Boolean): StateRendering? {
            if (!receivesLogs && !receivesSpans) {
                return null
            }
            return entries.firstOrNull { it.configValue == configured } ?: if (receivesLogs) ASSOCIATION else VERBOSE
        }
    }
}
