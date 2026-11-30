package io.embrace.android.embracesdk.internal.instance

/**
 * The lifecycle state of the SDK.
 */
internal enum class SdkState {

    /**
     * The SDK has not started yet.
     */
    NotStarted,

    /**
     * An attempt to start the SDK did not succeed. The SDK will not attempt to start again.
     */
    Failed,

    /**
     * The SDK is enabled: it serves public API calls. It becomes enabled partway through its start, which returns once the
     * instance it enabled has finished its init.
     */
    Enabled,

    /**
     * The SDK was disabled. This state is terminal.
     */
    Disabled,
}
