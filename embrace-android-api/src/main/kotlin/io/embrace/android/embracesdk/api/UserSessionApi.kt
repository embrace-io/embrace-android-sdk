@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.api

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.session.UserSessionEventListener

/**
 * The public API that is used to interact with user sessions.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface UserSessionApi {

    /**
     * Adds a property to the current user session, overwriting any previous property set with the given key. If a property already
     * exists with the given name and a different scope, the existing property will be removed and replaced.
     *
     * @param key       The case-sensitive key to be used for this property. The maximum length for this is 128 characters. A key passed in
     * that exceeds the maximum length will be truncated.
     * @param value     The value associated with the given key. The maximum length for this is 1024 characters. A value passed in that
     * exceeds the maximum length will be truncated.
     * @param scope     The lifetime scope of the property. Use [PropertyScope.UserSession] for properties that are cleared
     * at the end of the user session, [PropertyScope.Process] for properties that survive user session boundaries but not process
     * death, or [PropertyScope.Permanent] for properties that persist through app launches. Defaults to
     * [PropertyScope.UserSession].
     *
     * @return True if the property was successfully added. Reasons this may fail include an invalid key or value, or if the
     * session has exceeded its total properties limit.
     */
    public fun addUserSessionProperty(
        key: String,
        value: String,
        scope: PropertyScope = PropertyScope.UserSession,
    ): Boolean

    /**
     * Removes a property from the current user session.
     *
     * @return true if a property with that name had previously existed.
     */
    public fun removeUserSessionProperty(key: String): Boolean

    /**
     * Ends the current user session and starts a new one.
     */
    public fun endUserSession()

    /**
     * Registers a listener that is invoked for the user session lifecycle events that occur from now on. Use
     * [SdkStateApi.currentUserSessionId] for the active user session. Registering the same listener again has no effect.
     */
    @Deprecated("Register in Embrace.start(context) { userSession { addListener(listener) } } instead.")
    public fun addUserSessionListener(listener: UserSessionListener)

    /**
     * Unregisters a listener that was registered with
     * [UserSessionConfig.addListener][io.embrace.android.embracesdk.config.UserSessionConfig.addListener] when the SDK
     * started. Has no effect if the listener is not registered.
     */
    public fun removeUserSessionEventListener(listener: UserSessionEventListener)

    /**
     * Unregisters a listener. Has no effect if the listener is not registered.
     */
    @Deprecated("Use removeUserSessionEventListener() with a UserSessionEventListener instead.")
    public fun removeUserSessionListener(listener: UserSessionListener)
}
