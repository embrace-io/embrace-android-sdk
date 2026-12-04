package io.embrace.android.embracesdk.session

/**
 * Listens for events in the user session lifecycle.
 *
 * @see UserSessionEvent
 */
public fun interface UserSessionEventListener {

    /**
     * Invoked when a [UserSessionEvent] occurs in the user session lifecycle.
     */
    public fun onUserSessionEvent(event: UserSessionEvent)
}
