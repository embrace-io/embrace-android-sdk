package io.embrace.android.embracesdk.session

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Represents an event in the user session lifecycle.
 */
public sealed class UserSessionEvent(

    /**
     * ID representing the user session.
     */
    public val userSessionId: String,
) {

    /**
     * A user session is active. This event is fired in the following conditions:
     *
     * 1. When a new user session starts
     * 2. When an existing user session is restored in a new process
     *
     * It's important to note that the same userSessionId value may be present in multiple, distinct events of
     * [UserSessionActive]. This API is primarily intended so that library consumers can perform operations when a user
     * session is brought into memory, such as setting a user ID or user session properties.
     */
    public class UserSessionActive private constructor(userSessionId: String) : UserSessionEvent(userSessionId) {

        /**
         * Creates instances for SDK use.
         */
        public companion object {

            /**
             * Creates a [UserSessionActive] event.
             */
            @InternalApi
            public fun create(userSessionId: String): UserSessionActive = UserSessionActive(userSessionId)
        }
    }

    /**
     * The current user session has ended.
     */
    public class UserSessionEnded private constructor(userSessionId: String) : UserSessionEvent(userSessionId) {

        /**
         * Creates instances for SDK use.
         */
        public companion object {

            /**
             * Creates a [UserSessionEnded] event.
             */
            @InternalApi
            public fun create(userSessionId: String): UserSessionEnded = UserSessionEnded(userSessionId)
        }
    }
}
