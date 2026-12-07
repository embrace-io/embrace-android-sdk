package io.embrace.android.embracesdk.internal.session

import io.embrace.android.embracesdk.session.UserSessionEvent

/**
 * Listens for events in the 'user session' lifecycle.
 */
fun interface UserSessionListener {

    fun onUserSessionEvent(event: UserSessionEvent)
}
