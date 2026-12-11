package io.embrace.android.embracesdk.session

/**
 * Listens for events in the user session lifecycle.
 *
 * @see UserSessionEvent
 */
public fun interface UserSessionEventListener {

    /**
     * Invoked on a background thread when a [UserSessionEvent] occurs in the user session lifecycle.
     * Events are invoked in the order in which they happened.
     */
    public fun onUserSessionEvent(event: UserSessionEvent)
}
