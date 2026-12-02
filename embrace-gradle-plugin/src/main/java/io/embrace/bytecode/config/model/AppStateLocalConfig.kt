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
     * The renderings the SDK knows. The SDK reads the raw text, so declaring them here only makes an unsupported value fail the
     * build rather than fall back to the default at run time.
     */
    enum class Rendering {

        @SerialName("association")
        ASSOCIATION,

        @SerialName("verbose")
        VERBOSE,
    }
}
