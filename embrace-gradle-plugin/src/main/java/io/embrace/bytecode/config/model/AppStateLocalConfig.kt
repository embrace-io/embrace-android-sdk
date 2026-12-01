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
     * Mirrors the SDK's own StateRendering enum. The constant's name is instrumented as text, so an SDK that does not
     * know it uses its default. Declaring the values here rather than taking a String means an unsupported value fails
     * the build.
     */
    enum class Rendering {

        @SerialName("association")
        ASSOCIATION,

        @SerialName("verbose")
        VERBOSE,
    }
}
