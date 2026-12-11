package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig

/**
 * The layout session telemetry is persisted in that a test runs against.
 */
enum class PersistenceMode(val multiFileEnabled: Boolean) {

    /**
     * Each session part is cached and stored as a single payload.
     */
    SingleFile(false),

    /**
     * Each session part is persisted as a directory of files that is reconstructed into a payload.
     */
    MultiFile(true),
    ;

    /**
     * The `pct_multi_file_persistence_enabled` remote config value that selects this mode.
     */
    val pctEnabled: Float
        get() = if (multiFileEnabled) 100.0f else 0.0f

    /**
     * The resolved persistence config that selects this mode.
     */
    fun config(): PersistenceConfig = PersistenceConfig(multiFileEnabled = { multiFileEnabled })

    companion object {
        fun parameters(): List<Array<Any>> = entries.map { arrayOf(it) }

        /**
         * Every combination of [PersistenceMode] and [otelSdkModes], persistence mode first.
         */
        fun <T : Any> parameters(otelSdkModes: Collection<T>): List<Array<Any>> =
            entries.flatMap { persistenceMode -> otelSdkModes.map { arrayOf(persistenceMode, it) } }
    }
}
