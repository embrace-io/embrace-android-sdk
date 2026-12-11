package io.embrace.android.embracesdk.internal.session.message

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.delivery.caching.SINGLE_FILE_PERSISTENCE_DEPRECATION
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.SessionPartToken

/**
 * Factory that creates payload envelopes.
 */
interface PayloadFactory {

    /**
     * Starts a session in response to a state event.
     */
    fun startPayloadWithState(
        state: ProcessState,
        timestamp: Long,
        coldStart: Boolean,
        userSessionPartIndex: () -> Int,
        sessionPartNumber: () -> Int,
    ): SessionPartToken?

    /**
     * Ends a session in response to a state event.
     */
    fun endPayloadWithState(
        state: ProcessState,
        timestamp: Long,
        initial: SessionPartToken,
    ): Envelope<SessionPartPayload>?

    /**
     * Handles an uncaught exception, ending the session and saving the session to disk.
     */
    fun endPayloadWithCrash(
        state: ProcessState,
        timestamp: Long,
        initial: SessionPartToken,
        crashId: String,
    ): Envelope<SessionPartPayload>?

    /**
     * Provides a snapshot of the active session
     */
    @Deprecated(SINGLE_FILE_PERSISTENCE_DEPRECATION)
    fun snapshotPayload(state: ProcessState, timestamp: Long, initial: SessionPartToken): Envelope<SessionPartPayload>?

    /**
     * Starts a session manually.
     */
    fun startSessionWithManual(
        state: ProcessState,
        timestamp: Long,
        userSessionPartIndex: () -> Int,
        sessionPartNumber: () -> Int,
    ): SessionPartToken?

    /**
     * Ends a session manually.
     */
    fun endSessionWithManual(timestamp: Long, initial: SessionPartToken): Envelope<SessionPartPayload>?

    /**
     * Create and return and empty [Envelope] for a [LogPayload] based on the current state of the SDK
     */
    fun createEmptyLogEnvelope(): Envelope<LogPayload>
}
