package io.embrace.android.embracesdk.internal.state

/**
 * How state reaches the app's own receivers of telemetry.
 *
 * @param configValue the value that selects the rendering in the app's config file
 */
enum class StateRendering(val configValue: String) {

    /**
     * A span carries the numbers of the changes around it, and each change is sent as an event to resolve them with.
     */
    ASSOCIATION("association"),

    /**
     * A span also carries every state's value, which leaves nothing to look up.
     */
    VERBOSE("verbose"),
    ;

    companion object {

        /**
         * The rendering for an app, or null if the app has nothing that receives telemetry.
         *
         * Where the app chose none, it depends on the app's receivers: change events travel as log records, so an app that
         * receives no logs has nothing to resolve a span's numbers with and gets the values on the span instead.
         *
         * @param configured what the app's config file says, which may be nothing or a value this SDK does not know
         */
        fun resolve(configured: String, receivesLogs: Boolean, receivesSpans: Boolean): StateRendering? = when {
            !receivesLogs && !receivesSpans -> null
            else -> entries.firstOrNull { it.configValue == configured }
                ?: if (receivesLogs) ASSOCIATION else VERBOSE
        }
    }
}
