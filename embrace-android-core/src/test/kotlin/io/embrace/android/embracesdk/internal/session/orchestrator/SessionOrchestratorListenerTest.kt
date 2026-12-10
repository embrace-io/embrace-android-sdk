package io.embrace.android.embracesdk.internal.session.orchestrator

import android.app.ActivityManager
import android.app.Application
import io.embrace.android.embracesdk.SessionStateEvent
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
import io.embrace.android.embracesdk.fakes.FakeSessionPartWriter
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
import io.embrace.android.embracesdk.internal.store.StoreWriteBatcher
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

internal class SessionOrchestratorListenerTest {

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
    private lateinit var instrumentationRegistry: InstrumentationRegistry
    private lateinit var fakeDataSource: FakeDataSource
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var startupClassifier: StartupClassifierImpl
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var destination: FakeTelemetryDestination
    private var orchestratorStartTimeMs: Long = 0
    private var failNextPartPreparation = false
    private var partWriter: FakeSessionPartWriter? = null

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
        )
    }

    @Test
    fun `USER_SESSION_ACTIVE fired on fresh session transitions`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        // registration fires immediately since a session is already active
        val events = collectEvents(SessionStateEvent.UserSessionActive::class)
        assertEquals(1, events.size)

        // manual end always starts a new user session
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        assertEquals(2, events.size)

        // foreground/background within max duration keeps same user session
        orchestrator.onBackground()
        orchestrator.onForeground()
        assertEquals(2, events.size)

        // exceeds duration - new background-only user session active
        clock.tick(maxDurationMs + 1)
        orchestrator.onBackground()
        assertEquals(3, events.size)

        // foregrounding ends background-only session
        orchestrator.onForeground()
        assertEquals(4, events.size)
    }

    @Test
    fun `user session events queued by a transition are delivered when the transition throws`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events =
            collectEvents(SessionStateEvent.UserSessionActive::class, SessionStateEvent.UserSessionEnded::class)
        clock.tick(10000)

        // the manual end queues the ending and the new user session, then fails preparing the new part
        failNextPartPreparation = true
        runCatching { orchestrator.endSessionWithManual() }

        assertEquals(
            listOf(
                SessionStateEvent.UserSessionActive::class,
                SessionStateEvent.UserSessionEnded::class,
                SessionStateEvent.UserSessionActive::class,
            ),
            events.map { it::class },
        )
    }

    @Test
    fun `the part writer learns that a transition is over when it throws after the old part ended`() {
        val writer = FakeSessionPartWriter().also { partWriter = it }
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val before = writer.changeEndedCount
        clock.tick(10000)

        // the old part has ended by the time preparing the new one fails, so no new part reaches the writer
        failNextPartPreparation = true
        runCatching { orchestrator.endSessionWithManual() }

        assertTrue(writer.inProgressSessions.isEmpty())
        assertEquals(before + 1, writer.changeEndedCount)
    }

    @Test
    fun `USER_SESSION_ACTIVE not fired by session part transitions when restored session continues`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND, stateStoreOverride = restoredStateStore())
        // registration fires immediately since the restored session is still active
        val events = collectEvents(SessionStateEvent.UserSessionActive::class)
        assertEquals(1, events.size)

        // session part transitions within max duration do not fire USER_SESSION_ACTIVE again
        orchestrator.onBackground()
        orchestrator.onForeground()
        assertEquals(1, events.size)
    }

    @Test
    fun `USER_SESSION_ENDED fired when user session terminates`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events = collectEvents(SessionStateEvent.UserSessionEnded::class)

        // manual end terminates then creates a new session
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        assertEquals(1, events.size)

        // foreground/background within max duration
        orchestrator.onBackground()
        orchestrator.onForeground()
        assertEquals(1, events.size)

        // exceeds max duration - background will end existing user session
        clock.tick(maxDurationMs + 1)
        orchestrator.onBackground()
        assertEquals(2, events.size)

        // foregrounding after a period when a user session has ended will result in the ending of the background-only one that was started
        orchestrator.onForeground()
        assertEquals(3, events.size)
    }

    @Test
    fun `event order on manual end is USER_SESSION_ACTIVE then USER_SESSION_ENDED then USER_SESSION_ACTIVE then NEW_SESSION_PART`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events = mutableListOf<SessionStateEvent>()
        // registration fires USER_SESSION_ACTIVE immediately
        orchestrator.addUserSessionListener { event -> events.add(event) }

        clock.tick(10000)
        orchestrator.endSessionWithManual()

        assertEquals(
            listOf(
                SessionStateEvent.UserSessionActive::class,
                SessionStateEvent.UserSessionEnded::class,
                SessionStateEvent.UserSessionActive::class,
            ),
            events.map { it::class },
        )
    }

    @Test
    fun `multiple listeners all notified`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)

        val events1 = mutableListOf<SessionStateEvent>()
        val events2 = mutableListOf<SessionStateEvent>()
        orchestrator.addUserSessionListener { event -> events1.add(event) }
        orchestrator.addUserSessionListener { event -> events2.add(event) }

        clock.tick(10000)
        orchestrator.endSessionWithManual()
        assertEquals(events1.map { it::class to it.userSessionId }, events2.map { it::class to it.userSessionId })
        assertTrue(events1.any { it is SessionStateEvent.UserSessionActive })
    }

    @Test
    fun `adding a listener fires USER_SESSION_ACTIVE immediately when a session is active`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events = mutableListOf<SessionStateEvent>()
        orchestrator.addUserSessionListener { event -> events.add(event) }
        assertEquals(listOf(SessionStateEvent.UserSessionActive::class), events.map { it::class })
    }

    @Test
    fun `exception in listener is swallowed and does not prevent other listeners from being notified`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)

        var secondListenerInvoked = false
        orchestrator.addUserSessionListener { error("simulated listener failure") }
        orchestrator.addUserSessionListener { secondListenerInvoked = true }

        clock.tick(10000)
        orchestrator.endSessionWithManual()
        assertTrue(secondListenerInvoked)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
        assertEquals("simulated listener failure", errorHandler.warningMessages.first().throwable?.message)
    }

    @Test
    fun `registering a listener from within a listener callback does not deadlock`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)

        val innerEvents = mutableListOf<SessionStateEvent>()
        var innerRegistered = false
        orchestrator.addUserSessionListener {
            if (!innerRegistered) {
                innerRegistered = true
                orchestrator.addUserSessionListener { event ->
                    innerEvents.add(event)
                }
            }
        }

        assertTrue(innerRegistered)
        assertEquals(listOf(SessionStateEvent.UserSessionActive::class), innerEvents.map { it::class })
    }

    @Test
    fun `ending the user session from a listener runs after the in-progress transition completes`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        orchestrator.onBackground()
        clock.tick(maxDurationMs + 1)

        val events = mutableListOf<SessionStateEvent>()
        var partSeenByListener: SessionPartToken? = null
        orchestrator.addUserSessionListener { event ->
            events.add(event)
            if (event is SessionStateEvent.UserSessionActive && partSeenByListener == null && events.size > 1) {
                partSeenByListener = sessionTracker.getActiveSessionPart()
                orchestrator.endSessionWithManual()
            }
        }
        events.clear()

        // foregrounding after inactivity starts a new user session, whose listener ends it straight away
        orchestrator.onForeground()

        // the listener sees the part the transition created, not the one it ended
        val seen = checkNotNull(partSeenByListener)
        assertEquals(ProcessState.FOREGROUND, seen.processState)

        // the manual end replaced that part with another, rather than being overwritten by the outer transition
        val active = checkNotNull(sessionTracker.getActiveSessionPart())
        assertEquals(seen.sessionPartNumber + 1, active.sessionPartNumber)

        assertEquals(
            listOf(
                SessionStateEvent.UserSessionEnded::class,
                SessionStateEvent.UserSessionActive::class,
                SessionStateEvent.UserSessionEnded::class,
                SessionStateEvent.UserSessionActive::class,
            ),
            events.map { it::class },
        )
        assertEquals(events[1].userSessionId, events[2].userSessionId)
        assertEquals(events[3].userSessionId, orchestrator.currentUserSession()?.userSessionId)
    }

    @Test
    fun `removed listener receives no further events`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events = mutableListOf<SessionStateEvent>()
        val listener = UserSessionListener { events.add(it) }
        orchestrator.addUserSessionListener(listener)
        assertEquals(1, events.size)

        orchestrator.removeUserSessionListener(listener)
        clock.tick(10000)
        orchestrator.endSessionWithManual()

        // no events delivered after removal
        assertEquals(1, events.size)
    }

    @Test
    fun `registering the same listener twice dedups and fires the immediate event only once`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events = mutableListOf<SessionStateEvent>()
        val listener = UserSessionListener { events.add(it) }
        orchestrator.addUserSessionListener(listener)
        orchestrator.addUserSessionListener(listener)

        assertEquals(listOf(SessionStateEvent.UserSessionActive::class), events.map { it::class })

        clock.tick(10000)
        orchestrator.endSessionWithManual()

        assertEquals(
            listOf(
                SessionStateEvent.UserSessionActive::class,
                SessionStateEvent.UserSessionEnded::class,
                SessionStateEvent.UserSessionActive::class,
            ),
            events.map { it::class },
        )
    }

    @Test
    fun `removing an unregistered listener is a no-op`() {
        configService = sessionBehaviorConfig()
        createOrchestrator(ProcessState.FOREGROUND)
        val events = mutableListOf<SessionStateEvent>()
        orchestrator.addUserSessionListener { events.add(it) }
        val sizeAfterRegistration = events.size

        orchestrator.removeUserSessionListener { }

        clock.tick(10000)
        orchestrator.endSessionWithManual()

        // the still-registered listener keeps receiving events
        assertTrue(events.size > sizeAfterRegistration)
    }

    private fun restoredStateStore() = FakePersistedSdkStateStore().apply {
        update {
            userSession = UserSessionMetadata.Classified(
                startTimeMs = clock.now(),
                userSessionId = "restored-id",
                userSessionNumber = 7L,
                maxDurationSecs = TimeUnit.MILLISECONDS.toSeconds(maxDurationMs),
                inactivityTimeoutSecs = TimeUnit.MILLISECONDS.toSeconds(inactivityMs),
                partIndex = 1,
                lastActivityMs = clock.now(),
                isBackgroundOnly = false,
            )
        }
    }

    private fun sessionBehaviorConfig() = FakeConfigService(
        config = EmbraceConfig(backgroundActivity = { BackgroundActivityConfig(captureEnabled = { true }) }),
        sessionBehavior = FakeUserSessionBehavior(
            maxSessionDurationMs = maxDurationMs,
            sessionInactivityTimeoutMs = inactivityMs,
        ),
    )

    private fun collectEvents(vararg targetTypes: kotlin.reflect.KClass<out SessionStateEvent>): MutableList<SessionStateEvent> {
        val events = mutableListOf<SessionStateEvent>()
        orchestrator.addUserSessionListener { event ->
            if (targetTypes.any { it.isInstance(event) }) {
                events.add(event)
            }
        }
        return events
    }

    private fun createOrchestrator(
        state: ProcessState,
        ordinalStoreOverride: FakeOrdinalStore? = null,
        stateStoreOverride: PersistedSdkStateStore? = null,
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
                if (failNextPartPreparation) {
                    failNextPartPreparation = false
                    error("preparing the session part failed")
                }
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
            StoreWriteBatcher { it() },
            stateStoreOverride ?: FakePersistedSdkStateStore(),
            errorHandler,
            fakeBackgroundWorker(),
            TestUuidSource(),
            startupClassifier,
            partWriter,
        ).apply {
            attach()
            start()
        }
        orchestratorStartTimeMs = clock.now()
        userSessionPropertiesService.addProperty("key", "value", PropertyScope.USER_SESSION)
    }
}
