@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk

/**
 * Listens for events in the user session lifecycle.
 */
@Deprecated(
    "Use io.embrace.android.embracesdk.session.UserSessionEventListener instead.",
    ReplaceWith("UserSessionEventListener", "io.embrace.android.embracesdk.session.UserSessionEventListener"),
)
public fun interface UserSessionListener {

    /**
     * Invoked when a [SessionStateEvent] occurs in the user session lifecycle.
     */
    public fun onSessionStateEvent(event: SessionStateEvent)
}
