package io.embrace.bytecode.config.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Represents the app state configuration element specified in the Embrace config file.
 */
@Serializable
data class AppStateLocalConfig(
    /**
     * How much state detail is exposed to the app's own processors and exporters: `association` or `verbose`.
     */
    @SerialName("rendering")
    val rendering: String? = null,
) : java.io.Serializable {

    companion object {
        @Suppress("ConstPropertyName")
        private const val serialVersionUID = 1L
    }
}
