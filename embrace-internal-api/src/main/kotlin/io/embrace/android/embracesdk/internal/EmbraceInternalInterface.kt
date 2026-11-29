package io.embrace.android.embracesdk.internal

/**
 * Provides an internal interface to Embrace that is intended for use by hosted SDKs as their sole source of communication
 * with the Android SDK. This is not publicly supported and methods can change at any time.
 */
interface EmbraceInternalInterface {

    /**
     * Whether the Network Span Forwarding feature is enabled
     */
    fun isNetworkSpanForwardingEnabled(): Boolean

    /**
     * Adds a key-value-pair to the 'resource' object on session and log envelopes.
     *
     * This can be used to add arbitrary values such as the hybrid SDK's versioning for example.
     * It should be used sparingly and a schema must be agreed with the backend before
     * setting values here.
     */
    fun addEnvelopeResource(key: String, value: String)

    /**
     * Sets the version of the hosted SDK, e.g. the Embrace React Native/Flutter/Unity SDK. Null or empty values
     * are ignored.
     */
    fun setHostedSdkVersion(version: String?)

    /**
     * Sets the version of the platform the hosted SDK runs on, e.g. React Native/Dart/Unity. Null or empty values
     * are ignored.
     */
    fun setHostedPlatformVersion(version: String?)

    /**
     * The current time by the Android SDK's own clock, in milliseconds since the epoch. A hosted SDK takes the time it
     * passes to [reportState] from here, because timestamps from other clocks may be rejected.
     */
    fun getSdkCurrentTimeMs(): Long

    /**
     * Reports that the state named [name], which the Android SDK defines, took [value] at [timeMs] by the clock
     * [getSdkCurrentTimeMs] reads. The hosted layer can see things the Android SDK cannot, such as the screen a hosted
     * framework is showing. Reporting a name the Android SDK has no state for is a no-op, since a report alone does not
     * create a state. When both layers report, the most recent value wins.
     */
    fun reportState(name: String, value: String, timeMs: Long)
}
