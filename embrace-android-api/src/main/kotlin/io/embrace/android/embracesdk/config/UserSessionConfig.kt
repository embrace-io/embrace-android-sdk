package io.embrace.android.embracesdk.config

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.session.UserSessionEventListener

/**
 * Configures how the app observes user sessions.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
@SdkConfigDsl
public interface UserSessionConfig {

    /**
     * Registers a listener that is invoked for user session lifecycle events, starting with the user session that is
     * active when the SDK starts, if there is one, or else the first user session to become active, until it is removed with
     * `Embrace.removeUserSessionEventListener()`. Registering the same listener again has no effect.
     */
    public fun addListener(listener: UserSessionEventListener)
}
