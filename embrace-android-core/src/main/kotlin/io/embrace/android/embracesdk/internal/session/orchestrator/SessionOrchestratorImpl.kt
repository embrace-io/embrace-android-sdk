@file:Suppress("DEPRECATION")

@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.startup.StartupClassifier
import io.embrace.android.embracesdk.internal.arch.startup.StartupType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.delivery.caching.PayloadCachingService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.BACKGROUND_ONLY_MARKER
import io.embrace.android.embracesdk.internal.session.SessionPartToken
import io.embrace.android.embracesdk.internal.session.UserSessionListener
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.UserSessionState
import io.embrace.android.embracesdk.internal.session.UserSessionState.Active
import io.embrace.android.embracesdk.internal.session.id.SessionPartTracker
import io.embrace.android.embracesdk.internal.session.isRestoredDifferentlyFrom
import io.embrace.android.embracesdk.internal.session.message.PayloadFactory
import io.embrace.android.embracesdk.internal.session.toPersisted
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.session.UserSessionEvent
import java.util.concurrent.TimeUnit
import kotlin.math.max

internal class SessionOrchestratorImpl(
    private val processStateTracker: ProcessStateTracker,
    private val payloadFactory: PayloadFactory,
    private val clock: Clock,
    private val configService: ConfigService,
    private val sessionTracker: SessionPartTracker,
    private val boundaryDelegate: OrchestratorBoundaryDelegate,
    private val payloadStore: PayloadStore?,
    private val payloadCachingService: PayloadCachingService?,
    private val instrumentationRegistry: InstrumentationRegistry,
    private val destination: TelemetryDestination,
    private val backgroundStartupSessionPartSpan: BackgroundStartupSessionPartSpan,
    private val sessionPartSpanAttrPopulator: SessionPartSpanAttrPopulator,
    private val ordinalStore: OrdinalStore,
    private val stateStore: PersistedSdkStateStore,
    private val errorHandler: ErrorHandler,
    private val backgroundWorker: BackgroundWorker,
    userSessionEventWorker: BackgroundWorker,
    private val uuidSource: UuidSource,
    private val startupClassifier: StartupClassifier,
    private val sessionPartWriter: SessionPartWriter?,
) : SessionOrchestrator {

    /**
     * Tracks whether the foreground phase comes from a cold start or not.
     */
    private var coldStart = true
    private val lock = Any()
    private val userSessionEvents = UserSessionEventDispatcher(errorHandler, userSessionEventWorker)

    @Volatile
    private var state = processStateTracker.getAppState()

    @Volatile
    private var userSessionState: UserSessionState = UserSessionState.Initializing

    @Volatile
    private var lastManualEndMs: Long? = null

    private var inactivityTimerState: SessionTimerState? = null
    private var maxDurationTimerState: SessionTimerState? = null
    private var backgroundStartupWindowTimerState: SessionTimerState? = null
    private var lastActivityTimerState: SessionTimerState? = null

    @Volatile
    override var userSessionRestoreDecision: UserSessionRestoreDecision? = null
        private set

    /**
     * Loads any persisted user session and registers the orchestrator's listeners. Must be called once, straight after construction.
     */
    fun attach() {
        loadPersistedUserSession()
        processStateTracker.addListener(this)
        sessionTracker.addSessionPartEndListener(instrumentationRegistry)
        sessionTracker.addSessionPartChangeListener(instrumentationRegistry)
    }

    override fun start() {
        EmbTrace.trace(sectionName = "start-first-session", recordDuration = true) { createInitialSessionPart() }
    }

    override fun startDeliveringUserSessionEvents() {
        synchronized(lock) {
            userSessionEvents.startDelivering()
        }
    }

    private fun loadPersistedUserSession() {
        synchronized(lock) {
            userSessionState = errorHandler.guardSdkCode(SdkErrorType.UserSessionLoadFail, UserSessionState.NoActiveSession) {
                val stored = stateStore.snapshot().userSession
                val overMaxDuration = stored?.isOverMaxDuration(clock) ?: false
                val inactive = stored?.isInactive(clock) ?: false
                when {
                    stored == null -> UserSessionState.NoActiveSession

                    // Current timestamp not congruent with stored user session's timestamp, so clear the cache
                    clock.now() < stored.startTimeMs -> {
                        stateStore.update { userSession = null }
                        userSessionRestoreDecision = stored.toTerminatedDecision(EmbUserSessionTerminationReasonValues.CLOCK_MISMATCH)
                        UserSessionState.NoActiveSession
                    }

                    // Continue a background-only user session if it won't extend it beyond its max duration
                    // Don't set any expiry timers those aren't applicable when the user isn't considered active
                    stored.isBackgroundOnly && !overMaxDuration -> {
                        userSessionRestoreDecision = stored.toRestoredDecision()
                        Active(stored)
                    }

                    // Continue a user session if it won't extend it beyond its max duration and is within its inactivity grace period
                    !stored.isBackgroundOnly && !overMaxDuration && !inactive -> {
                        userSessionRestoreDecision = stored.toRestoredDecision()
                        scheduleMaxDurationTimeout(stored)
                        Active(stored)
                    }

                    else -> {
                        // A stored session that isn't being continued ended in the dead process - record the matching reason so
                        // resurrection can stamp its final part as terminated.
                        userSessionRestoreDecision = stored.toTerminatedDecision(
                            if (overMaxDuration) {
                                EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED
                            } else {
                                EmbUserSessionTerminationReasonValues.INACTIVITY
                            },
                        )
                        UserSessionState.NoActiveSession
                    }
                }
            }
            currentUserSession()?.let { userSessionEvents.enqueue(UserSessionEvent.UserSessionActive.create(it.userSessionId)) }
        }
    }

    private fun UserSessionMetadata.Classified.toRestoredDecision(): UserSessionRestoreDecision.Restored =
        UserSessionRestoreDecision.Restored(userSessionId = userSessionId, backgroundOnly = isBackgroundOnly)

    private fun UserSessionMetadata.Classified.toTerminatedDecision(reason: String): UserSessionRestoreDecision.Terminated =
        UserSessionRestoreDecision.Terminated(userSessionId = userSessionId, backgroundOnly = isBackgroundOnly, reason = reason)

    private fun createInitialSessionPart() {
        val timestamp = clock.now()
        transitionState(
            transitionType = TransitionType.Initial,
            timestamp = timestamp,
            newSessionAction = {
                payloadFactory.startPayloadWithState(
                    state = state,
                    timestamp = timestamp,
                    coldStart = true,
                    userSessionPartIndex = ::incrementPartIndex,
                    sessionPartNumber = ::incrementSessionPartNumber,
                )
            },
        )
    }

    override fun onForeground() {
        backgroundStartupSessionPartSpan.onForeground()
        // Hold the lock as we cancel the inactivity timer and determine the transition type. The lock would be acquired in
        // transitionState() anyway so we're just hanging on to it for the entire duration instead of dropping and reacquiring it again.
        synchronized(lock) {
            inactivityTimerState?.cancel()
            inactivityTimerState = null
            val metadata = currentUserSession()
            val transitionType = if (metadata?.isBackgroundOnly == true) {
                TransitionType.BackgroundOnlySessionEnd
            } else if (metadata?.isInactive(clock) == true) {
                TransitionType.InactivityForeground
            } else if (metadata?.isOverMaxDuration(clock) == true) {
                TransitionType.MaxDuration
            } else {
                TransitionType.OnForeground
            }

            val timestamp = clock.now()

            transitionState(
                transitionType = transitionType,
                timestamp = timestamp,
                oldSessionAction = { initial: SessionPartToken ->
                    payloadFactory.endPayloadWithState(ProcessState.Background, timestamp, initial)
                },
                newSessionAction = {
                    payloadFactory.startPayloadWithState(
                        state = ProcessState.Foreground,
                        timestamp = timestamp,
                        coldStart = coldStart,
                        userSessionPartIndex = ::incrementPartIndex,
                        sessionPartNumber = ::incrementSessionPartNumber,
                    )
                },
                earlyTerminationCondition = {
                    return@transitionState shouldRunOnForeground(state)
                },
            )
            coldStart = false
        }
    }

    override fun onBackground() {
        val timestamp = clock.now()
        transitionState(
            transitionType = TransitionType.OnBackground,
            timestamp = timestamp,
            oldSessionAction = { initial: SessionPartToken ->
                payloadFactory.endPayloadWithState(ProcessState.Foreground, timestamp, initial)
            },
            newSessionAction = {
                payloadFactory.startPayloadWithState(
                    state = ProcessState.Background,
                    timestamp = timestamp,
                    coldStart = false,
                    userSessionPartIndex = ::incrementPartIndex,
                    sessionPartNumber = ::incrementSessionPartNumber,
                )
            },
            earlyTerminationCondition = {
                return@transitionState shouldRunOnBackground(state)
            },
        )
    }

    override fun endSessionWithManual() {
        val timestamp = clock.now()
        transitionState(
            transitionType = TransitionType.EndManual,
            timestamp = timestamp,
            oldSessionAction = { initial: SessionPartToken ->
                payloadFactory.endSessionWithManual(timestamp, initial)
            },
            newSessionAction = {
                lastManualEndMs = timestamp
                payloadFactory.startSessionWithManual(
                    state = state,
                    timestamp = timestamp,
                    userSessionPartIndex = ::incrementPartIndex,
                    sessionPartNumber = ::incrementSessionPartNumber,
                )
            },
            earlyTerminationCondition = {
                return@transitionState shouldEndManualSession(
                    configService,
                    clock,
                    currentUserSession()?.startTimeMs,
                    lastManualEndMs,
                )
            },
        )
    }

    override fun close() {
        userSessionEvents.close()
        sessionPartWriter?.close()
    }

    override fun handleCrash(crashId: String) {
        val timestamp = clock.now()
        transitionState(
            transitionType = TransitionType.Crash,
            timestamp = timestamp,
            oldSessionAction = { initial: SessionPartToken ->
                payloadFactory.endPayloadWithCrash(state, timestamp, initial, crashId)
            },
            crashId = crashId,
        )

        sessionPartWriter?.onCrash()
    }

    override fun onSessionDataUpdate() {
        if (state == ProcessState.Background) {
            payloadCachingService?.reportBackgroundActivityStateChange()
        }
    }

    override fun currentUserSession(): UserSessionMetadata? =
        (userSessionState as? Active)?.metadata

    override fun addUserSessionListener(listener: UserSessionListener) {
        userSessionEvents.addListener(listener)
    }

    override fun removeUserSessionListener(listener: UserSessionListener) {
        userSessionEvents.removeListener(listener)
    }

    /**
     * This function is responsible for transitioning state from one session to another. This can
     * be summarised in 3 steps:
     *
     * 1. End the current session or background activity.
     * 2. Clean up any previous session state.
     * 3. Start the next session or background activity.
     *
     * @param transitionType    The transition type
     * @param oldSessionAction  The action that ends the old session or background activity (if any).
     * The initial session object (if any) is passed as a parameter to allow building a full payload.
     * @param newSessionAction  The action that starts the new session or background activity (if any).
     * If a new session is created this must return a session object containing the initial state.
     */
    private fun transitionState(
        transitionType: TransitionType,
        timestamp: Long,
        oldSessionAction: ((initial: SessionPartToken) -> Envelope<SessionPartPayload>?)? = null,
        newSessionAction: (Provider<SessionPartToken?>)? = null,
        earlyTerminationCondition: () -> Boolean = { false },
        crashId: String? = null,
    ) {
        // supplied business logic says that we can't perform a transition yet.
        // exit early & retain the current state instead.
        if (earlyTerminationCondition()) {
            return
        }
        synchronized(lock) {
            if (earlyTerminationCondition()) { // optimization: check again after acquiring lock
                return
            }

            // the user session the transition starts with. If the next launch would restore the one it ends with differently, the state
            // is written soon rather than with the batch, so that a process death shortly after doesn't leave the next launch continuing
            // an ended session, misreading its background-only flag or reusing a part index
            val sessionBefore = currentUserSession()
            var userSessionWritten = false

            // the user session events this transition queues are handed to the delivery worker once it has finished, so that
            // listeners see the session part and process state it set. The finally hands them over even if it throws, so
            // they aren't held until the next transition
            try {
                EmbTrace.trace("transition-state-start") {
                    // first, disable any previous periodic caching so the job doesn't overwrite the to-be saved session
                    payloadCachingService?.stopCaching()
                    lastActivityTimerState?.cancel()

                    val endingSession = sessionTracker.getActiveSessionPart()
                    if (endingSession != null) {
                        sessionPartSpanAttrPopulator.populateSessionPartSpanEndAttrs(
                            endType = transitionType.lifeEventType(state),
                            crashId = crashId,
                            coldStart = endingSession.isColdStart,
                            endAttributes = transitionType.endAttributes,
                        )
                    }

                    // calculate new session state
                    val endAppState = transitionType.postTransitionEndState(state)
                    val newSessionPart = sessionTracker.newActiveSessionPart(
                        endSessionPartCallback = {
                            // End the current session or background activity, if either exist.
                            EmbTrace.trace("end-current-session") {
                                processEndMessage(oldSessionAction?.invoke(this))
                            }

                            // persist the stopped session part span
                            sessionPartWriter?.onSessionPartEnded(
                                sessionPartId = sessionPartId,
                                crashing = transitionType == TransitionType.Crash,
                            )
                        },
                        startSessionPartCallback = {
                            // the previous session part has fully ended at this point. Transition the user session
                            // before creating the new session part so that the user session is always ready
                            transitionUserSession(transitionType, endAppState, timestamp)

                            // create the next session part span if we should, and update the SDK state to reflect the
                            // transition
                            EmbTrace.trace("create-new-session") {
                                newSessionAction?.invoke()
                            }
                        },
                        postTransitionProcessState = endAppState,
                    )

                    // update the current state of the SDK
                    state = endAppState

                    // update newly created session part and user session, if applicable
                    val userSession = currentUserSession()
                    if (newSessionPart != null) {
                        if (userSession != null) {
                            // persist partIndex to handle user session restoration in new process
                            setActiveUserSession(userSession.withPartIndex(newSessionPart.userSessionPartIndex))

                            if (endAppState == ProcessState.Foreground) {
                                sessionTracker.setProcessStateSummary(newSessionPart.sessionPartId, userSession.userSessionId)
                            }
                        }

                        // written with the new part's index; a batched write already due can still land between the user session's
                        // update and the part index's, for the instant before this one runs. In the multi-file mode it is queued ahead
                        // of the part's own files, which share the worker; the single-file mode's first snapshot runs on another worker,
                        // so it only narrows the window
                        if (currentUserSession().isRestoredDifferentlyFrom(sessionBefore)) {
                            userSessionWritten = true
                            stateStore.writeSoon()
                        }
                        boundaryDelegate.prepareForNewSessionPart()
                        sessionPartSpanAttrPopulator.populateSessionPartSpanStartAttrs(newSessionPart, userSession)
                        backgroundStartupSessionPartSpan.onSessionPartStarted()
                        if (transitionType != TransitionType.Crash) {
                            // create the directory that holds this session part's telemetry
                            sessionPartWriter?.onSessionPartStarted(
                                timestamp = timestamp,
                                userSessionId = userSession?.userSessionId ?: "",
                                sessionPartId = newSessionPart.sessionPartId,
                            )

                            scheduleLastActivityUpdate(userSession, endAppState)

                            // initiate periodic caching of the payload if a new session has started.
                            // multi-file mode writes as telemetry changes, so it needs no tick.
                            if (!multiFilePersistenceEnabled()) {
                                EmbTrace.trace("initiate-periodic-caching") {
                                    updatePeriodicCacheAttrs()
                                    payloadCachingService?.startCaching(
                                        newSessionPart,
                                        endAppState,
                                    ) { state, timestamp, zygote, onSnapshot ->
                                        synchronized(lock) {
                                            updatePeriodicCacheAttrs()
                                            payloadFactory.snapshotPayload(state, timestamp, zygote)?.let(onSnapshot)
                                        }
                                    }
                                }
                            }
                        }
                    } else if (transitionType == TransitionType.OnBackground) {
                        // if a new session hasn't been created when we background, cache an empty envelope to be used
                        // in case a native crash needs to be sent in the future after the current process dies
                        payloadStore?.cacheEmptyCrashEnvelope(payloadFactory.createEmptyLogEnvelope())
                    }
                }
            } finally {
                // a transition that made no part, or threw before the write above, still writes the user session soon
                if (!userSessionWritten) {
                    errorHandler.guardSdkCode(SdkErrorType.PersistedSdkStateWriteFail) {
                        if (currentUserSession().isRestoredDifferentlyFrom(sessionBefore)) {
                            stateStore.writeSoon()
                        }
                    }
                }
                // a transition that threw after starting a part still links the spans that end in it
                if (sessionTracker.getActiveSessionPart() != null) {
                    backgroundStartupSessionPartSpan.onSessionPartStarted()
                }
                userSessionEvents.submitPending()
            }
        }
    }

    /**
     * Schedules the user session to end once its inactivity timeout has elapsed since its last activity.
     */
    private fun scheduleInactivityTimeout(metadata: UserSessionMetadata.Classified?) {
        inactivityTimerState?.cancel()
        if (metadata != null && !metadata.isBackgroundOnly) {
            val timeoutMs = metadata.inactivityTimeoutSecs * 1_000L
            val remainingMs = timeoutMs - (clock.now() - metadata.lastActivityMs)
            inactivityTimerState = SessionTimerState(
                backgroundWorker.schedule<Unit>(
                    command = {
                        errorHandler.guardSdkCode(SdkErrorType.UserSessionTimerFail, ::onInactivityTimeout)
                    },
                    delay = remainingMs.coerceIn(0, timeoutMs),
                    unit = TimeUnit.MILLISECONDS,
                ),
            )
        }
    }

    /**
     * Keeps the persisted last activity time of the user session fresh while the app is in the
     * foreground, so a process that dies mid-session can tell on relaunch whether the user session
     * was still active. Nothing else updates it between session part transitions, which can be
     * hours apart.
     */
    private fun scheduleLastActivityUpdate(metadata: UserSessionMetadata?, endProcessState: ProcessState) {
        if (endProcessState != ProcessState.Foreground) {
            return
        }
        val intervalMs = lastActivityUpdateIntervalMs(metadata)
        // guarded, as a throw from a fixed-delay task cancels every later run
        val future = backgroundWorker.scheduleWithFixedDelay(
            {
                errorHandler.guardSdkCode(SdkErrorType.UserSessionTimerFail) {
                    synchronized(lock) { updateUserSessionActivityIfStale(clock.now(), intervalMs) }
                }
            },
            intervalMs,
            intervalMs,
            TimeUnit.MILLISECONDS,
        ) ?: return
        lastActivityTimerState = SessionTimerState(future)
    }

    private fun scheduleMaxDurationTimeout(metadata: UserSessionMetadata?) {
        if (metadata is UserSessionMetadata.Classified && !metadata.isBackgroundOnly) {
            maxDurationTimerState?.cancel()
            val remainingSecs = metadata.maxDurationSecs - ((clock.now() - metadata.startTimeMs) / 1_000L)
            val delay = max(remainingSecs, 0)
            maxDurationTimerState = SessionTimerState(
                backgroundWorker.schedule<Unit>(
                    { errorHandler.guardSdkCode(SdkErrorType.UserSessionTimerFail, ::onMaxDurationTimeout) },
                    delay,
                    TimeUnit.SECONDS,
                ),
            )
        }
    }

    /**
     * Cancels and clears the background-startup window timer once it's no longer needed
     */
    private fun clearBackgroundStartupWindowTimer() {
        backgroundStartupWindowTimerState?.cancel()
        backgroundStartupWindowTimerState = null
    }

    private fun onMaxDurationTimeout() {
        synchronized(lock) {
            val metadata = currentUserSessionIfClassified()
            if (metadata == null || metadata.isBackgroundOnly) {
                return
            }
            val currentAppState = state
            val timestamp = clock.now()
            val captureNextPart = currentAppState != ProcessState.Background ||
                configService.config.backgroundActivity.captureEnabled
            transitionState(
                transitionType = TransitionType.MaxDuration,
                timestamp = timestamp,
                oldSessionAction = { initial: SessionPartToken ->
                    payloadFactory.endPayloadWithState(currentAppState, timestamp, initial)
                },
                newSessionAction = {
                    if (captureNextPart) {
                        payloadFactory.startPayloadWithState(
                            state = currentAppState,
                            timestamp = timestamp,
                            coldStart = false,
                            userSessionPartIndex = ::incrementPartIndex,
                            sessionPartNumber = ::incrementSessionPartNumber,
                        )
                    } else {
                        null
                    }
                },
            )
        }
    }

    private fun onInactivityTimeout() {
        synchronized(lock) {
            val metadata = currentUserSessionIfClassified()
            if (metadata == null || metadata.isBackgroundOnly) {
                return
            }
            val timestamp = clock.now()
            transitionState(
                transitionType = TransitionType.InactivityTimeout,
                timestamp = timestamp,
                oldSessionAction = { initial: SessionPartToken ->
                    payloadFactory.endPayloadWithState(ProcessState.Background, timestamp, initial)
                },
                newSessionAction = {
                    if (configService.config.backgroundActivity.captureEnabled) {
                        payloadFactory.startPayloadWithState(
                            state = ProcessState.Background,
                            timestamp = timestamp,
                            coldStart = false,
                            userSessionPartIndex = ::incrementPartIndex,
                            sessionPartNumber = ::incrementSessionPartNumber,
                        )
                    } else {
                        null
                    }
                },
                earlyTerminationCondition = { state != ProcessState.Background },
            )
        }
    }

    private fun incrementPartIndex(): Int = (currentUserSession()?.partIndex ?: 0) + 1

    private fun incrementSessionPartNumber(): Int {
        return ordinalStore.incrementAndGet(Ordinal.SessionPart) {
            currentUserSession()?.userSessionNumber?.toInt() ?: 1
        }
    }

    private fun processEndMessage(envelope: Envelope<SessionPartPayload>?) {
        envelope?.let {
            payloadStore?.storeSessionPartPayload(envelope)
        }
    }

    private fun multiFilePersistenceEnabled(): Boolean =
        configService.config.persistence.multiFileEnabled

    private fun updatePeriodicCacheAttrs() {
        destination.addSessionPartAttribute(EmbSessionAttributes.EMB_TERMINATED, true.toString())
    }

    private fun updateUserSessionActivityIfStale(timestamp: Long, updateIntervalMs: Long) {
        currentUserSessionIfClassified()?.let { current ->
            if (timestamp - current.lastActivityMs >= updateIntervalMs) {
                setActiveUserSession(current.withNewActivity(timestamp))
            }
        }
    }

    private fun lastActivityUpdateIntervalMs(metadata: UserSessionMetadata?): Long =
        if (metadata == null || metadata.inactivityTimeoutSecs <= SHORT_INACTIVITY_TIMEOUT_CUTOFF_SECS) {
            LAST_ACTIVITY_UPDATE_SHORT_MS
        } else {
            LAST_ACTIVITY_UPDATE_LONG_MS
        }

    /**
     * Decides what to do with the user session at the start of a session-part transition.
     */
    private fun transitionUserSession(transitionType: TransitionType, endProcessState: ProcessState, timestamp: Long) {
        when {
            // User session does not need to be modified when the part transition is happening due to a crash
            transitionType == TransitionType.Crash -> {}

            // The SDK started in the background.
            // With background capture on, create an unclassified user session unless one was restored. With it off, a user session
            // only starts with the first session part. Either way schedule a task to resolve the startup when the background-startup
            // window elapses.
            transitionType == TransitionType.Initial && state == ProcessState.Background -> {
                if (userSessionState !is Active) {
                    if (configService.config.backgroundActivity.captureEnabled) {
                        val newMetadata = createUnclassifiedUserSession(timestamp)
                        setActiveUserSession(newMetadata)
                        userSessionEvents.enqueue(UserSessionEvent.UserSessionActive.create(newMetadata.userSessionId))
                    }
                } else {
                    // a restored user session still ends at its inactivity deadline
                    scheduleSessionEndTimers(endProcessState)
                }
                backgroundStartupWindowTimerState = SessionTimerState(
                    backgroundWorker.schedule<Unit>(
                        { errorHandler.guardSdkCode(SdkErrorType.UserSessionTimerFail, ::resolveBackgroundStartup) },
                        BACKGROUND_STARTUP_WINDOW_MS,
                        TimeUnit.MILLISECONDS,
                    ),
                )
            }

            // User session being ended explicitly - end current one and start a new one based on the expected endAppState.
            transitionType.endsUserSession -> {
                val backgroundCaptureDisabled = !configService.config.backgroundActivity.captureEnabled
                if (endProcessState == ProcessState.Background && backgroundCaptureDisabled) {
                    // the background-startup window timer is left running: it still drops the session part span recording since SDK start
                    terminateActiveUserSession()
                } else {
                    clearBackgroundStartupWindowTimer()
                    transitionToNewUserSession(timestamp, endProcessState)
                }
                scheduleSessionEndTimers(endProcessState)
            }

            // Transitions where the current user session may continue
            else -> {
                clearBackgroundStartupWindowTimer()

                // Update the current user session either by modifying the existing one or replacing it with a new one
                when (val current = currentUserSession()) {
                    is UserSessionMetadata.Unclassified -> setActiveUserSession(
                        current.classify(
                            isBackgroundOnly = endProcessState == ProcessState.Background,
                            updatedLastActivityMs = timestamp,
                        ),
                    )

                    is UserSessionMetadata.Classified ->
                        if (current.continueUserSession(timestamp, endProcessState)) {
                            setActiveUserSession(current.withNewActivity(timestamp))
                        } else {
                            transitionToNewUserSession(timestamp, endProcessState)
                        }

                    null -> transitionToNewUserSession(timestamp, endProcessState)
                }

                scheduleSessionEndTimers(endProcessState)
            }
        }
    }

    private fun createUnclassifiedUserSession(startTimeMs: Long): UserSessionMetadata.Unclassified =
        UserSessionMetadata.Unclassified(
            startTimeMs = startTimeMs,
            userSessionId = uuidSource.createUuid(),
            userSessionNumber = ordinalStore.incrementAndGet(Ordinal.UserSession).toLong(),
            maxDurationSecs = configService.sessionBehavior.getMaxSessionDurationMs() / 1_000L,
            inactivityTimeoutSecs = configService.sessionBehavior.getSessionInactivityTimeoutMs() / 1_000L,
            partIndex = 0,
            lastActivityMs = startTimeMs,
        )

    /**
     * The background-startup window elapsed without the app entering the foreground, so we assume the process creation was not
     * triggered by an app launch and classify the startup as background, and an unclassified user session, which only background
     * capture creates, as background-only. Whatever the classification, the session part span recording since SDK start may then
     * be dropped.
     */
    private fun resolveBackgroundStartup() {
        synchronized(lock) {
            // a task that started before the foreground cancelled it must not act on the foreground part
            if (state != ProcessState.Background) {
                return
            }
            val userSession = currentUserSession()
            // with background capture off no user session exists yet, but the startup is still resolved
            if (userSession is UserSessionMetadata.Unclassified || userSessionState == UserSessionState.NoActiveSession) {
                startupClassifier.assumeBackgroundStartup()
                // a startup already classified by an activity created inside the window leaves the user session as it is
                if (userSession is UserSessionMetadata.Unclassified && startupClassifier.startupType() == StartupType.Background) {
                    setActiveUserSession(userSession.classify(isBackgroundOnly = true))
                    destination.addSessionPartAttribute(EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART, BACKGROUND_ONLY_MARKER)
                }
            }
            // whether an activity created before the foreground is still alive decides the span
            backgroundStartupSessionPartSpan.onBackgroundStartupWindowElapsed()
        }
    }

    /**
     * Schedule the appropriate user session ending timers given the app state
     */
    private fun scheduleSessionEndTimers(endProcessState: ProcessState) {
        val userSession = currentUserSessionIfClassified()
        if (endProcessState == ProcessState.Foreground && maxDurationTimerState == null) {
            scheduleMaxDurationTimeout(userSession)
        } else if (endProcessState == ProcessState.Background) {
            scheduleInactivityTimeout(userSession)
        }
    }

    /**
     * Called when the active user session ends for any reason other than a crash. Terminates it, then start a new one based on
     * the post transition [ProcessState]
     */
    private fun transitionToNewUserSession(timestamp: Long, endProcessState: ProcessState) {
        // End current user session if it exists
        terminateActiveUserSession()

        // Start new user session, make it active, and queue the event announcing it to listeners. The caller is
        // responsible for scheduling the new session's end timers (see scheduleSessionEndTimers).
        val newMetadata = createUnclassifiedUserSession(timestamp).classify(isBackgroundOnly = endProcessState == ProcessState.Background)
        setActiveUserSession(newMetadata)
        userSessionEvents.enqueue(UserSessionEvent.UserSessionActive.create(newMetadata.userSessionId))
    }

    /**
     * Ends the active user session  and leaves the SDK with no active user session ([UserSessionState.Terminated]).
     */
    private fun terminateActiveUserSession() {
        currentUserSession()?.let {
            maxDurationTimerState?.cancel()
            maxDurationTimerState = null
            inactivityTimerState?.cancel()
            inactivityTimerState = null
            stateStore.update { userSession = null }
            userSessionState = UserSessionState.Terminated
            boundaryDelegate.cleanupAfterUserSessionEnd(it.userSessionId)
            userSessionEvents.enqueue(UserSessionEvent.UserSessionEnded.create(it.userSessionId))
        }
    }

    /**
     * Persists [metadata] and adopts it as the active user session. An unclassified user session is persisted as background-only
     * so that a process death inside the background-startup window reads as a background start, while remaining unclassified in memory
     * until the foreground transition or the window resolves it.
     */
    private fun setActiveUserSession(metadata: UserSessionMetadata) {
        val persisted = metadata.toPersisted()
        stateStore.update { userSession = persisted }
        userSessionState = Active(metadata)
    }

    private fun currentUserSessionIfClassified(): UserSessionMetadata.Classified? =
        currentUserSession() as? UserSessionMetadata.Classified

    /**
     * Returns true if this user session should continue and false if a new one should be started.
     */
    private fun UserSessionMetadata.Classified.continueUserSession(
        timestamp: Long,
        endProcessState: ProcessState,
    ): Boolean =
        when {
            // Don't continue session if current time is not congruent with the user session's timestamp
            timestamp < startTimeMs -> {
                false
            }

            // Don't continue user session if it's background-only and the app is going into the foreground
            isBackgroundOnly && endProcessState == ProcessState.Foreground -> false

            isOverMaxDuration(clock) -> false

            else -> true
        }

    private companion object {
        private const val SHORT_INACTIVITY_TIMEOUT_CUTOFF_SECS = 2 * 60
        private const val LAST_ACTIVITY_UPDATE_SHORT_MS = 20 * 1000L
        private const val LAST_ACTIVITY_UPDATE_LONG_MS = 60 * 1000L
    }
}
