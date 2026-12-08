package io.embrace.android.embracesdk.internal.config.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * This contains config values which can turn risky functionality completely off.
 * In normal circumstances these should never actually be used 🤞.
 */
@Serializable
data class KillSwitchRemoteConfig(

    @SerialName("sig_handler_detection")
    val sigHandlerDetection: Boolean? = null,

    @SerialName("jetpack_compose")
    val jetpackCompose: Boolean? = null,

    /**
     * Set to false to turn off screen tracking, and the vitals that depend on it.
     */
    @SerialName("screens")
    val screens: Boolean? = null,
)
