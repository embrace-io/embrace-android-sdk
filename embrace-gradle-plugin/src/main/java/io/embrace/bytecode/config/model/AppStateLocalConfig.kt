package io.embrace.bytecode.config.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AppStateLocalConfig(
    @SerialName("rendering")
    val rendering: Rendering? = null,
) : java.io.Serializable {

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
