package io.embrace.bytecode.config.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AppStateLocalConfig(

    /**
     * What the app's own OpenTelemetry processors and exporters are given of state: `association` or `verbose`.
     */
    @SerialName("rendering")
    val rendering: Rendering? = null,
) : java.io.Serializable {

    companion object {
        @Suppress("ConstPropertyName")
        private const val serialVersionUID = 1L
    }

    /**
     * Declaring the values here rather than taking a String means an unsupported value fails the build instead of
     * silently falling back to the default.
     */
    enum class Rendering {

        @SerialName("association")
        ASSOCIATION,

        @SerialName("verbose")
        VERBOSE,
    }
}
