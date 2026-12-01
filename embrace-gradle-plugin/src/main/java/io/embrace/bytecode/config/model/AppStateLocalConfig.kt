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
     * Accepted values. Deserialising any other string throws, which fails the Gradle task. [configValue] is the string
     * injected into the SDK.
     */
    enum class Rendering(val configValue: String) {

        @SerialName("association")
        ASSOCIATION("association"),

        @SerialName("verbose")
        VERBOSE("verbose"),
    }
}
