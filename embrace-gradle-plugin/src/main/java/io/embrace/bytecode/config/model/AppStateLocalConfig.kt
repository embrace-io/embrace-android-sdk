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
     * How state is rendered for the app's own OpenTelemetry processors and exporters. Declaring the values here rather
     * than taking a String means an unsupported value fails the build. The SDK is handed [text].
     */
    enum class Rendering(val text: String) {

        @SerialName("association")
        ASSOCIATION("association"),

        @SerialName("verbose")
        VERBOSE("verbose"),
    }
}
