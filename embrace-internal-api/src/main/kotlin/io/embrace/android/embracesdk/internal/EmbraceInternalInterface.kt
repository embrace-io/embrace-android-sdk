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
     * Reports [value] as the value of the state named [name], which took effect at [timestampMs] on the SDK's clock, as
     * `getSdkCurrentTimeMs()` reads it. The report is routed to whichever data source owns the state, and that source applies its own
     * checks. It does nothing unless the second version of state capture runs. Either text may be null, as a bridge can pass one:
     * a null value is an empty text and a null name an empty one, so neither throws, and the report is dropped and counted.
     */
    fun reportState(name: String?, value: String?, timestampMs: Long)
}
