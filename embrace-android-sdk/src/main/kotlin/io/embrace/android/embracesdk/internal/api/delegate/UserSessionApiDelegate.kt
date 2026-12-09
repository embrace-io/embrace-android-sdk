@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.api.UserSessionApi
import io.embrace.android.embracesdk.internal.capture.session.UserSessionPropertiesService
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionOrchestrator
import io.embrace.android.embracesdk.session.UserSessionEventListener

internal class UserSessionApiDelegate(
    private val userSessionPropertiesService: UserSessionPropertiesService,
    private val sessionOrchestrator: SessionOrchestrator,
) : UserSessionApi {

    /**
     * Adds a property to the current session.
     */
    override fun addUserSessionProperty(key: String, value: String, scope: PropertyScope): Boolean {
        val internalScope = when (scope) {
            PropertyScope.UserSession -> io.embrace.android.embracesdk.internal.capture.session.PropertyScope.UserSession
            PropertyScope.Process -> io.embrace.android.embracesdk.internal.capture.session.PropertyScope.Process
            PropertyScope.Permanent -> io.embrace.android.embracesdk.internal.capture.session.PropertyScope.Permanent
        }
        return userSessionPropertiesService.addProperty(key, value, internalScope)
    }

    /**
     * Removes a property from the current session.
     */
    override fun removeUserSessionProperty(key: String): Boolean {
        return userSessionPropertiesService.removeProperty(key)
    }

    /**
     * Ends the current session and starts a new one.
     */
    override fun endUserSession() {
        sessionOrchestrator.endSessionWithManual()
    }

    @Deprecated("Register in Embrace.start(context) { userSession { addListener(listener) } } instead.")
    override fun addUserSessionListener(listener: UserSessionListener) {
        sessionOrchestrator.addUserSessionListener(UserSessionListenerAdapter(listener))
    }

    override fun removeUserSessionEventListener(listener: UserSessionEventListener) {
        sessionOrchestrator.removeUserSessionListener(UserSessionEventListenerAdapter(listener))
    }

    @Deprecated("Use removeUserSessionEventListener() with a UserSessionEventListener instead.")
    override fun removeUserSessionListener(listener: UserSessionListener) {
        sessionOrchestrator.removeUserSessionListener(UserSessionListenerAdapter(listener))
    }
}
