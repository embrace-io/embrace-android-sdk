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
     * How recorded state is rendered for an app's own exporters. Declaring the values here rather
     * than taking a String means an unsupported value fails the build.
     */
    enum class Rendering(val value: String) {

        @SerialName("association")
        ASSOCIATION("association"),

        @SerialName("verbose")
        VERBOSE("verbose"),
    }
}
