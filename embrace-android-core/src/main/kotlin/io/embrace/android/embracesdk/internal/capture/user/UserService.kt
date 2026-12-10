package io.embrace.android.embracesdk.internal.capture.user

/**
 * Holds the user identifier, which is persisted across process launches.
 */
interface UserService {

    /**
     * The user identifier set via the public API.
     */
    var userIdentifier: String?

    /**
     * Registers a listener that is invoked whenever [userIdentifier] changes.
     */
    fun addUserIdentifierListener(listener: () -> Unit)
}
