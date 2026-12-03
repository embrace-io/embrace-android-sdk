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
     * Reports the value of a state the Android SDK captures, as the hosted SDK knows it: the screen, in an app whose
     * screens only the hosted layer can see. [name] is the state's name, [value] its value, and [timestampMs] when the
     * value took effect, read from the Android SDK's own clock with `getSdkCurrentTimeMs()`.
     *
     * Only states that the Android SDK already captures and that accept hosted values can be set. Other names, empty
     * values and timestamps outside the SDK clock's valid range are ignored. Null arguments are treated as empty
     * strings.
     */
    fun reportState(name: String?, value: String?, timestampMs: Long)
}
