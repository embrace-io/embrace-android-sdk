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
     * Mirrors the SDK's own AppStateRendering enum, which is instrumented by constant name.
     * Declaring the states here rather than taking a String means an unsupported value fails the
     * build instead of silently falling back to the default.
     */
    enum class Rendering {

        @SerialName("association")
        ASSOCIATION,

        @SerialName("verbose")
        VERBOSE,
    }
}
