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
     * setting values here. The Unity SDK reports its build GUID under the key `unity_build_id`, and the React
     * Native SDK its JavaScript patch number under `javascript_patch_number`. Only these two persist across launches,
     * and an empty value for either of them is ignored.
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
     * Records a JavaScript exception that the React Native SDK reports as the cause of the crash that follows.
     */
    fun logUnhandledJsException(
        name: String,
        message: String,
        type: String?,
        stacktrace: String?,
    )

    /**
     * Sets the React Native JavaScript bundle URL.
     */
    fun setJavaScriptBundleUrl(url: String)

    /**
     * Reports that the screen [name] is shown in the Activity currently resumed, as a navigation screen, stopping the reported
     * screen open, if any.
     * [navigationStartEpochMs] is when the navigation to it began, in epoch milliseconds on the SDK's clock (the one
     * `Embrace.getSdkCurrentTimeMs()` reads), not the raw wall clock, or null when the screen was returned to, as on a back
     * navigation.
     */
    fun startScreen(name: String, navigationStartEpochMs: Long?)

    /**
     * Stops the reported screen open, if any.
     */
    fun stopScreen()
}
