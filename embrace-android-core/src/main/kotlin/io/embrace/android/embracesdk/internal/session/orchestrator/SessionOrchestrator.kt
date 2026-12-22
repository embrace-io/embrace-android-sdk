package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.CrashTeardownHandler
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.session.UserSessionListener
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision

/**
 * Orchestrates the session and background activities in response to state changes and manual
 * requests to end sessions.
 */
interface SessionOrchestrator : ProcessStateListener, CrashTeardownHandler, AutoCloseable {

    /**
     * Start the orchestrator after all dependencies have finished initialization
     */
    fun start()

    /**
     * Ends the current session (if any) manually. This has no effect on background activities.
     */
    fun endSessionWithManual()

    /**
     * Reports a change to the underlying data or metadata of the current session. This means cached data for the session is stale and
     * should be updated if necessary.
     */
    fun onSessionDataUpdate()

    /**
     * Retrieves metadata on the current user session, if any exists.
     */
    fun currentUserSession(): UserSessionMetadata?

    /**
     * Registers a listener for the user session events delivered from now on.
     */
    fun addUserSessionListener(listener: UserSessionListener)

    /**
     * Unregisters a listener previously registered with [addUserSessionListener].
     */
    fun removeUserSessionListener(listener: UserSessionListener)

    /**
     * Releases the user session events held so far to the delivery worker. None is delivered before this.
     */
    fun startDeliveringUserSessionEvents()

    /**
     * The decision made at the startup of this SDK instance about whether or not a persisted user session will be continued or
     * implicitly terminated. If this is null, it means no persisted user session was found
     */
    val userSessionRestoreDecision: UserSessionRestoreDecision?
}

/**
 * How long after SDK init do we classify a startup in the background, and its user session if background capture is on, if an app
 * launch has not already classified them.
 */
internal const val BACKGROUND_STARTUP_WINDOW_MS = 5_000L
