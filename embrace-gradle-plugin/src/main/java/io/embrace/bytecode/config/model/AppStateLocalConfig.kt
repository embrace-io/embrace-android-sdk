package io.embrace.bytecode.config.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AppStateLocalConfig(
    /**
     * State rendering for the app's own exporters; JSON null leaves it unset.
     */
    @SerialName("rendering")
    val rendering: Rendering? = null,
) : java.io.Serializable {

    /**
     * Supported renderings. An enum rather than a String so a typo breaks the build instead of silently using the default.
     */
    enum class Rendering(val value: String) {

        @SerialName("association")
        ASSOCIATION("association"),

        @SerialName("verbose")
        VERBOSE("verbose"),
    }

    companion object {
        @Suppress("ConstPropertyName")
        private const val serialVersionUID = 1L
    }
}
