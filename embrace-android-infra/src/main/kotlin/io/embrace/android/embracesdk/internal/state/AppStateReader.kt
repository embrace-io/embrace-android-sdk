package io.embrace.android.embracesdk.internal.state

/**
 * Reads the recorded state with no lock.
 */
interface AppStateReader {

    /**
     * The snapshot that holds now.
     */
    fun current(): StateSnapshot

    /**
     * Returns the latest snapshot recorded at or before [timeMs] (SDK clock), or null if [timeMs] is older than every
     * retained snapshot. It never falls back to the oldest one.
     */
    fun snapshotAt(timeMs: Long): StateSnapshot?
}

/**
 * How state is exposed on spans to app-registered processors and exporters: association only, or verbose values.
 */
enum class StateRendering(val configValue: String) {
    ASSOCIATION("association"),
    VERBOSE("verbose"),
    ;

    companion object {
        /**
         * The rendering a config value names, by an exact match, or null for one this SDK does not know.
         */
        fun fromConfigValue(value: String?): StateRendering? = entries.firstOrNull { it.configValue == value }
    }
}
