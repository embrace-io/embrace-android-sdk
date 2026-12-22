package io.embrace.android.embracesdk.api

import io.embrace.android.embracesdk.LastRunEndState
import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * The public API used to read the SDK's state.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface SdkStateApi {

    /**
     * Whether or not the SDK has been started.
     *
     * @return true if the SDK is started, false otherwise
     */
    public val isStarted: Boolean

    /**
     * The ID Embrace uses to identify this device, or an empty string if the SDK hasn't started.
     */
    public val deviceId: String

    /**
     * The ID of the current user session. It is null if the SDK hasn't started, and an empty string if the SDK has started and there
     * is no user session, such as before the first session part of a process started in the background with background activity
     * capture off.
     */
    public val currentUserSessionId: String?

    /**
     * How the previous run of the app ended, or [LastRunEndState.Invalid] if the SDK hasn't started.
     */
    public val lastRunEndState: LastRunEndState
}
