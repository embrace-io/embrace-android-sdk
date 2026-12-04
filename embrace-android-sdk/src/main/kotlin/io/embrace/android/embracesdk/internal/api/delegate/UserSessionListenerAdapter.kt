@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.SessionStateEvent
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.session.UserSessionEvent
import io.embrace.android.embracesdk.session.UserSessionEventListener

/**
 * Bridges a public [UserSessionEventListener] to the internal one. Delegates [equals]/[hashCode] to the wrapped listener
 * so that a registered listener can be found again for removal despite being wrapped.
 */
internal class UserSessionEventListenerAdapter(
    private val delegate: UserSessionEventListener,
) : io.embrace.android.embracesdk.internal.session.UserSessionListener {
    override fun onUserSessionEvent(event: UserSessionEvent) = delegate.onUserSessionEvent(event)
    override fun equals(other: Any?): Boolean = other is UserSessionEventListenerAdapter && other.delegate == delegate
    override fun hashCode(): Int = delegate.hashCode()
}

/**
 * Bridges a deprecated public [UserSessionListener] to the internal one, with the same [equals]/[hashCode] delegation.
 */
internal class UserSessionListenerAdapter(
    private val delegate: UserSessionListener,
) : io.embrace.android.embracesdk.internal.session.UserSessionListener {
    override fun onUserSessionEvent(event: UserSessionEvent) = delegate.onSessionStateEvent(
        when (event) {
            is UserSessionEvent.UserSessionActive -> SessionStateEvent.UserSessionActive(event.userSessionId)
            is UserSessionEvent.UserSessionEnded -> SessionStateEvent.UserSessionEnded(event.userSessionId)
        },
    )
    override fun equals(other: Any?): Boolean = other is UserSessionListenerAdapter && other.delegate == delegate
    override fun hashCode(): Int = delegate.hashCode()
}
