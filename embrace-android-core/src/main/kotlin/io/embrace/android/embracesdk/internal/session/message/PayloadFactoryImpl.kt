package io.embrace.android.embracesdk.internal.session.message

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.delivery.caching.SINGLE_FILE_PERSISTENCE_DEPRECATION
import io.embrace.android.embracesdk.internal.envelope.log.LogEnvelopeSource
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.LifeEventType
import io.embrace.android.embracesdk.internal.session.SessionPartToken
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartSnapshotType
import io.embrace.android.embracesdk.internal.utils.EmbTrace

internal class PayloadFactoryImpl(
    private val payloadMessageCollator: PayloadMessageCollator,
    private val logEnvelopeSource: LogEnvelopeSource,
    private val configService: ConfigService,
    private val errorHandler: ErrorHandler,
) : PayloadFactory {

    override fun startPayloadWithState(
        state: ProcessState,
        timestamp: Long,
        coldStart: Boolean,
        userSessionPartIndex: () -> Int,
        sessionPartNumber: () -> Int,
    ): SessionPartToken? =
        when (state) {
            ProcessState.Foreground -> startSessionWithState(timestamp, coldStart, userSessionPartIndex, sessionPartNumber)
            ProcessState.Background -> startBackgroundActivityWithState(timestamp, coldStart, userSessionPartIndex, sessionPartNumber)
        }

    override fun endPayloadWithState(
        state: ProcessState,
        timestamp: Long,
        initial: SessionPartToken,
    ): Envelope<SessionPartPayload>? =
        when (state) {
            ProcessState.Foreground -> endSessionWithState(initial)
            ProcessState.Background -> endBackgroundActivityWithState(initial)
        }

    override fun endPayloadWithCrash(
        state: ProcessState,
        timestamp: Long,
        initial: SessionPartToken,
        crashId: String,
    ): Envelope<SessionPartPayload>? = when (state) {
        ProcessState.Foreground -> endSessionWithCrash(initial, crashId)
        ProcessState.Background -> endBackgroundActivityWithCrash(initial, crashId)
    }

    @Deprecated(SINGLE_FILE_PERSISTENCE_DEPRECATION)
    override fun snapshotPayload(
        state: ProcessState,
        timestamp: Long,
        initial: SessionPartToken,
    ): Envelope<SessionPartPayload>? =
        EmbTrace.trace("sf-payload-snapshot-build") {
            when (state) {
                ProcessState.Foreground -> snapshotSession(initial)
                ProcessState.Background -> snapshotBackgroundActivity(initial)
            }
        }

    override fun startSessionWithManual(
        state: ProcessState,
        timestamp: Long,
        userSessionPartIndex: () -> Int,
        sessionPartNumber: () -> Int,
    ): SessionPartToken? {
        if (state == ProcessState.Background && !isBackgroundActivityEnabled()) {
            return null
        }
        val startType = when (state) {
            ProcessState.Foreground -> LifeEventType.Manual
            ProcessState.Background -> LifeEventType.BkgndManual
        }
        return payloadMessageCollator.buildInitialPart(
            InitialEnvelopeParams(
                coldStart = false,
                startType = startType,
                startTime = timestamp,
                processState = state,
                userSessionPartIndex = userSessionPartIndex(),
                sessionPartNumber = sessionPartNumber(),
            ),
        )
    }

    override fun endSessionWithManual(timestamp: Long, initial: SessionPartToken): Envelope<SessionPartPayload>? {
        return endSessionPart(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.NormalEnd,
                errorHandler = errorHandler,
                continueMonitoring = true,
            ),
        )
    }

    override fun createEmptyLogEnvelope(): Envelope<LogPayload> {
        return logEnvelopeSource.getEmptySingleLogEnvelope()
    }

    private fun startSessionWithState(
        timestamp: Long,
        coldStart: Boolean,
        userSessionPartIndex: () -> Int,
        sessionPartNumber: () -> Int,
    ): SessionPartToken {
        return payloadMessageCollator.buildInitialPart(
            InitialEnvelopeParams(
                coldStart = coldStart,
                startType = LifeEventType.State,
                startTime = timestamp,
                processState = ProcessState.Foreground,
                userSessionPartIndex = userSessionPartIndex(),
                sessionPartNumber = sessionPartNumber(),
            ),
        )
    }

    private fun startBackgroundActivityWithState(
        timestamp: Long,
        coldStart: Boolean,
        userSessionPartIndex: () -> Int,
        sessionPartNumber: () -> Int,
    ): SessionPartToken? {
        if (!isBackgroundActivityEnabled()) {
            return null
        }

        // kept for backwards compat. the backend expects the start time to be 1 ms greater
        // than the adjacent session, and manually adjusts.
        val time = when {
            coldStart -> timestamp
            else -> timestamp + 1
        }
        return payloadMessageCollator.buildInitialPart(
            InitialEnvelopeParams(
                coldStart = coldStart,
                startType = LifeEventType.BkgndState,
                startTime = time,
                processState = ProcessState.Background,
                userSessionPartIndex = userSessionPartIndex(),
                sessionPartNumber = sessionPartNumber(),
            ),
        )
    }

    private fun endSessionWithState(initial: SessionPartToken): Envelope<SessionPartPayload>? {
        return endSessionPart(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.NormalEnd,
                errorHandler = errorHandler,
                continueMonitoring = isBackgroundActivityEnabled(),
            ),
        )
    }

    private fun endBackgroundActivityWithState(initial: SessionPartToken): Envelope<SessionPartPayload>? {
        if (!isBackgroundActivityEnabled()) {
            return null
        }

        // kept for backwards compat. the backend expects the start time to be 1 ms greater
        // than the adjacent session, and manually adjusts.
        return endSessionPart(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.NormalEnd,
                errorHandler = errorHandler,
                continueMonitoring = true,
            ),
        )
    }

    private fun endSessionWithCrash(
        initial: SessionPartToken,
        crashId: String,
    ): Envelope<SessionPartPayload>? {
        return endSessionPart(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.JvmCrash,
                errorHandler = errorHandler,
                continueMonitoring = false,
                crashId = crashId,
            ),
        )
    }

    private fun endBackgroundActivityWithCrash(
        initial: SessionPartToken,
        crashId: String,
    ): Envelope<SessionPartPayload>? {
        if (!isBackgroundActivityEnabled()) {
            return null
        }
        return endSessionPart(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.JvmCrash,
                errorHandler = errorHandler,
                continueMonitoring = false,
                crashId = crashId,
            ),
        )
    }

    /**
     * Called when the session is persisted every 2s to cache its state.
     */
    private fun snapshotSession(initial: SessionPartToken): Envelope<SessionPartPayload> {
        return payloadMessageCollator.buildFinalEnvelope(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.PeriodicCache,
                errorHandler = errorHandler,
                continueMonitoring = true,
            ),
        )
    }

    private fun snapshotBackgroundActivity(initial: SessionPartToken): Envelope<SessionPartPayload>? {
        if (!isBackgroundActivityEnabled()) {
            return null
        }
        return payloadMessageCollator.buildFinalEnvelope(
            FinalEnvelopeParams(
                initial = initial,
                endType = SessionPartSnapshotType.PeriodicCache,
                errorHandler = errorHandler,
                continueMonitoring = true,
            ),
        )
    }

    /**
     * Ends the session part described by [params], returning its envelope if one is needed.
     */
    private fun endSessionPart(params: FinalEnvelopeParams): Envelope<SessionPartPayload>? =
        when {
            envelopeRequired() -> payloadMessageCollator.buildFinalEnvelope(params)
            else -> {
                payloadMessageCollator.endSessionPart(params)
                null
            }
        }

    private fun envelopeRequired(): Boolean = !configService.config.persistence.multiFileEnabled

    private fun isBackgroundActivityEnabled(): Boolean = configService.config.backgroundActivity.captureEnabled
}
