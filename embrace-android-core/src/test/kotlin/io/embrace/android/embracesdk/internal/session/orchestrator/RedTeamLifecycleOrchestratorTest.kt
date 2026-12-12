@file:Suppress("DEPRECATION")
@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.orchestrator

import android.app.ActivityManager
import android.app.Application
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeDataSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeLogLimitingService
import io.embrace.android.embracesdk.fakes.FakeMetadataService
import io.embrace.android.embracesdk.fakes.FakeOrdinalStore
import io.embrace.android.embracesdk.fakes.FakePayloadMessageCollator
import io.embrace.android.embracesdk.fakes.FakePayloadStore
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeUserService
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.fakes.FakeVersionChecker
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.behavior.FakeUserSessionBehavior
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.arch.startup.StartupClassifierImpl
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.session.PropertyScope
import io.embrace.android.embracesdk.internal.capture.session.UserSessionPropertiesService
import io.embrace.android.embracesdk.internal.config.resolved.BackgroundActivityConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.delivery.caching.PayloadCachingService
import io.embrace.android.embracesdk.internal.delivery.caching.PayloadCachingServiceImpl
import io.embrace.android.embracesdk.internal.session.SessionPartToken
import io.embrace.android.embracesdk.internal.session.UserSessionListener
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.session.caching.PeriodicSessionPartCacher
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.id.SessionPartTracker
import io.embrace.android.embracesdk.internal.session.id.SessionPartTrackerImpl
import io.embrace.android.embracesdk.internal.session.message.PayloadFactoryImpl
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.session.UserSessionEvent
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Red-team tests for session event delivery and restored user sessions. The setup is copied from
 * SessionOrchestratorListenerTest.
 */
internal class RedTeamLifecycleOrchestratorTest {

    private lateinit var orchestrator: SessionOrchestratorImpl
    private lateinit var payloadFactory: PayloadFactoryImpl
    private lateinit var payloadCollator: FakePayloadMessageCollator
    private lateinit var logEnvelopeSource: FakeLogEnvelopeSource
    private lateinit var appStateTracker: FakeProcessStateTracker
    private lateinit var clock: FakeClock
    private lateinit var configService: FakeConfigService
    private lateinit var userService: FakeUserService
    private lateinit var store: FakePayloadStore
    private lateinit var userSessionPropertiesService: UserSessionPropertiesService
    private lateinit var sessionTracker: SessionPartTracker
    private lateinit var payloadCachingService: PayloadCachingService
    private lateinit var sessionCacheExecutor: BlockingScheduledExecutorService
    private lateinit var userSessionEventExecutor: BlockingScheduledExecutorService
    private lateinit var instrumentationRegistry: InstrumentationRegistry
    private lateinit var fakeDataSource: FakeDataSource
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var startupClassifier: StartupClassifierImpl
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var destination: FakeTelemetryDestination

    private val maxDurationMs = TimeUnit.MINUTES.toMillis(10)
    private val inactivityMs = TimeUnit.MINUTES.toMillis(5)

    @Before
    fun setUp() {
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        startupClassifier = StartupClassifierImpl()
        configService = FakeConfigService(
            config = EmbraceConfig(
                backgroundActivity = { BackgroundActivityConfig(captureEnabled = { true }) },
            ),
            sessionBehavior = FakeUserSessionBehavior(
                maxSessionDurationMs = maxDurationMs,
                sessionInactivityTimeoutMs = inactivityMs,
            ),
        )
    }

    @Test
    fun `F1 a listener told of a new user session sees the session part the transition created`() {
        // the worker is as quick as it can be: it runs the delivery the moment it is submitted
        createOrchestrator(ProcessState.Foreground, inlineEventWorker = true)
        orchestrator.onBackground()
        clock.tick(maxDurationMs + 1)
        val partBeforeForeground = checkNotNull(sessionTracker.getActiveSessionPart())

        var partSeenByListener: SessionPartToken? = null
        orchestrator.addUserSessionListener { event ->
            if (event is UserSessionEvent.UserSessionActive) {
                partSeenByListener = sessionTracker.getActiveSessionPart()
            }
        }
        // foregrounding after the maximum duration starts a new user session
        orchestrator.onForeground()

        val seen = checkNotNull(partSeenByListener)
        assertNotEquals("the listener saw the part that had just ended", partBeforeForeground.sessionPartId, seen.sessionPartId)
        assertEquals(ProcessState.Foreground, seen.processState)
    }

    @Test
    fun `F13 a listener added after start is told of the active user session whether or not the worker is busy`() {
        createOrchestrator(ProcessState.Foreground)
        val addedWhileBusy = mutableListOf<UserSessionEvent>()
        orchestrator.addUserSessionListener { addedWhileBusy.add(it) }
        userSessionEventExecutor.runCurrentlyBlocked()

        // the worker is now idle
        val addedWhenIdle = mutableListOf<UserSessionEvent>()
        orchestrator.addUserSessionListener { addedWhenIdle.add(it) }
        userSessionEventExecutor.runCurrentlyBlocked()

        assertEquals(1, addedWhileBusy.size)
        assertEquals(
            "a listener added after the worker went idle is told nothing, one added before it did is told",
            addedWhileBusy.map { it::class to it.userSessionId },
            addedWhenIdle.map { it::class to it.userSessionId },
        )
    }

    @Test
    fun `F9 a background-only user session ended by a foreground cold start has its final part marked`() {
        val persistedId = "persisted-background-only"
        // the tracker reports foreground from construction, as ActivityProcessLifecycleTracker does for a foreground process
        createOrchestrator(ProcessState.Foreground, stateStoreOverride = backgroundOnlyStateStore(persistedId))
        userSessionEventExecutor.runCurrentlyBlocked()

        // the persisted user session did not survive the foreground start: a new one is active
        assertNotEquals(persistedId, orchestrator.currentUserSession()?.userSessionId)

        // its last part is either an in-process part carrying the marker, or one on disk stamped through the restore decision
        val markedInProcess = destination.sessionPartAttributeWrites.any { it.first == EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART }
        val decision = orchestrator.userSessionRestoreDecision
        val markedThroughDecision = decision is UserSessionRestoreDecision.Terminated &&
            decision.userSessionId == persistedId &&
            decision.reason == EmbSessionAttributes.EmbUserSessionTerminationReasonValues.BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED
        assertTrue("no final marker in process and the restore decision is $decision", markedInProcess || markedThroughDecision)
    }

    private fun backgroundOnlyStateStore(userSessionId: String) = FakePersistedSdkStateStore().apply {
        update {
            userSession = UserSessionMetadata.Classified(
                startTimeMs = clock.now(),
                userSessionId = userSessionId,
                userSessionNumber = 7L,
                maxDurationSecs = TimeUnit.MILLISECONDS.toSeconds(maxDurationMs),
                inactivityTimeoutSecs = TimeUnit.MILLISECONDS.toSeconds(inactivityMs),
                partIndex = 1,
                lastActivityMs = clock.now(),
                isBackgroundOnly = true,
            )
        }
    }

    private fun createOrchestrator(
        state: ProcessState,
        ordinalStoreOverride: FakeOrdinalStore? = null,
        stateStoreOverride: PersistedSdkStateStore? = null,
        inlineEventWorker: Boolean = false,
    ) {
        store = FakePayloadStore()
        appStateTracker = FakeProcessStateTracker(state)
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { initializeService(clock.now()) }
        destination = FakeTelemetryDestination()
        payloadCollator = FakePayloadMessageCollator(currentSessionPartSpan = currentSessionPartSpan)
        logEnvelopeSource = FakeLogEnvelopeSource()
        payloadFactory = PayloadFactoryImpl(
            payloadMessageCollator = payloadCollator,
            logEnvelopeSource = logEnvelopeSource,
            configService = configService,
            errorHandler = errorHandler,
        )
        val propertiesService = FakeUserSessionPropertiesService()
        userSessionPropertiesService = object : UserSessionPropertiesService by propertiesService {
            override fun prepareForNewSessionPart() {
                propertiesService.prepareForNewSessionPart()
            }
        }
        userService = FakeUserService()
        sessionTracker = SessionPartTrackerImpl(
            activityManager = lazyOf<ActivityManager?>(null),
            errorHandler = errorHandler,
            versionChecker = FakeVersionChecker(true),
        )
        sessionCacheExecutor = BlockingScheduledExecutorService(clock, true)
        userSessionEventExecutor = BlockingScheduledExecutorService(clock, true)
        payloadCachingService = PayloadCachingServiceImpl(
            PeriodicSessionPartCacher(
                BackgroundWorker(sessionCacheExecutor),
                errorHandler,
            ),
            clock,
            object : SessionIdsProvider {
                override fun getCurrentSessionPartId(): String = sessionTracker.getActiveSessionPartId() ?: ""
                override fun getCurrentUserSessionId(): String = ""
                override fun getActiveSessionIds(): SessionIdsSnapshot =
                    SessionIdsSnapshot(userSessionId = "", sessionPartId = sessionTracker.getActiveSessionPartId() ?: "")
            },
            store,
        )
        fakeDataSource = FakeDataSource(Application())
        instrumentationRegistry = InstrumentationRegistryImpl(
            errorHandler,
        ).apply {
            add { fakeDataSource }
        }

        orchestrator = SessionOrchestratorImpl(
            appStateTracker,
            payloadFactory,
            clock,
            configService,
            sessionTracker,
            OrchestratorBoundaryDelegate(
                userSessionPropertiesService,
            ),
            store,
            payloadCachingService,
            instrumentationRegistry,
            destination,
            SessionPartSpanAttrPopulatorImpl(
                destination = destination,
                startupDurationProvider = { 0 },
                appVersionStartupCounterProvider = { null },
                logLimitingService = FakeLogLimitingService(),
                metadataService = FakeMetadataService(),
                processIdentifier = "process-id",
                experimentRecordsProvider = { null },
            ),
            ordinalStoreOverride ?: FakeOrdinalStore(),
            stateStoreOverride ?: FakePersistedSdkStateStore(),
            errorHandler,
            fakeBackgroundWorker(),
            if (inlineEventWorker) fakeBackgroundWorker() else BackgroundWorker(userSessionEventExecutor),
            TestUuidSource(),
            startupClassifier,
            null,
        ).apply {
            attach()
            start()
            startDeliveringUserSessionEvents()
        }
        userSessionPropertiesService.addProperty("key", "value", PropertyScope.UserSession)
    }
}
