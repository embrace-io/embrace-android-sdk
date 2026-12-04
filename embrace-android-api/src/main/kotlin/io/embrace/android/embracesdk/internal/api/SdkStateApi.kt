package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.LastRunEndState
import io.embrace.android.embracesdk.annotation.InternalApi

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
     * The ID that Embrace uses to identify this device. Returns an empty string if the SDK has not been started.
     */
    public val deviceId: String

    /**
     * The ID of the current user session, or null if the SDK has not been started.
     */
    public val currentUserSessionId: String?

    /**
     * How the previous run of the app ended. Returns [LastRunEndState.Invalid] if the SDK has not been started.
     */
    public val lastRunEndState: LastRunEndState
}
