package io.embrace.android.embracesdk.internal.capture.metadata

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class AppEnvironment(val isDebug: Boolean) {

    val environment: Environment = if (isDebug) Environment.Dev else Environment.Prod

    @Serializable
    enum class Environment(val value: String) {
        @SerialName("dev")
        Dev("dev"),

        @SerialName("prod")
        Prod("prod"),

        @SerialName("UNKNOWN")
        Unknown("UNKNOWN"),
    }
}
