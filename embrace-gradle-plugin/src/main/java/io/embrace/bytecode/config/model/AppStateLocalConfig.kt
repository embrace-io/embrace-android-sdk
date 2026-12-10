package io.embrace.bytecode.config.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AppStateLocalConfig(
    @SerialName("rendering")
    val rendering: Rendering? = null,
) : java.io.Serializable {

    companion object {
        @Suppress("ConstPropertyName")
        private const val serialVersionUID = 1L
    }

    /**
     * How state is rendered for the app's own OpenTelemetry exporters and processors. Declaring the values here
     * rather than taking a String means an unsupported value fails the build instead of silently falling back to
     * the default.
     */
    enum class Rendering {

        @SerialName("association")
        ASSOCIATION,

        @SerialName("verbose")
        VERBOSE,
    }
}
