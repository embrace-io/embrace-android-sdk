@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.session.orchestrator

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import io.embrace.android.embracesdk.assertions.assertCountedDown
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeDataSource
import io.embrace.android.embracesdk.fakes.FakeEnvelopeMetadataSource
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeLogLimitingService
import io.embrace.android.embracesdk.fakes.FakeMetadataService
import io.embrace.android.embracesdk.fakes.FakeOrdinalStore
import io.embrace.android.embracesdk.fakes.FakePayloadMessageCollator
import io.embrace.android.embracesdk.fakes.FakePayloadStore
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.fakes.FakeVersionChecker
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.behavior.FakeUserSessionBehavior
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityCreated
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.startup.StartupClassifierImpl
import io.embrace.android.embracesdk.internal.arch.startup.StartupType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.session.PropertyScope
import io.embrace.android.embracesdk.internal.capture.session.UserSessionPropertiesService
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.resolved.BackgroundActivityConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.delivery.caching.PayloadCachingService
import io.embrace.android.embracesdk.internal.delivery.caching.PayloadCachingServiceImpl
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.session.LifeEventType
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.attributes
import io.embrace.android.embracesdk.internal.session.caching.PeriodicSessionPartCacher
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.id.SessionPartTracker
import io.embrace.android.embracesdk.internal.session.id.SessionPartTrackerImpl
import io.embrace.android.embracesdk.internal.session.message.PayloadFactoryImpl
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.SpanProto
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateEditor
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues
import io.embrace.android.embracesdk.session.UserSessionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(Parameterized::class)
internal class SessionOrchestratorTest(
    private val persistenceMode: PersistenceMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters()
    }

    private lateinit var orchestrator: SessionOrchestratorImpl
    private lateinit var payloadFactory: PayloadFactoryImpl
    private lateinit var payloadCollator: FakePayloadMessageCollator
    private lateinit var logEnvelopeSource: FakeLogEnvelopeSource
    private lateinit var appStateTracker: FakeProcessStateTracker
    private lateinit var clock: FakeClock
    private lateinit var store: FakePayloadStore
    private lateinit var userSessionPropertiesService: UserSessionPropertiesService
    private lateinit var sessionTracker: SessionPartTracker
    private lateinit var payloadCachingService: PayloadCachingService
    private lateinit var sessionCacheExecutor: BlockingScheduledExecutorService
    private lateinit var inactivityWorkerExecutor: BlockingScheduledExecutorService
    private lateinit var userSessionEventExecutor: BlockingScheduledExecutorService
    private lateinit var instrumentationRegistry: InstrumentationRegistry
    private lateinit var fakeDataSource: FakeDataSource
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var startupClassifier: StartupClassifierImpl
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var destination: FakeTelemetryDestination
    private lateinit var eventBus: EventBus
    private lateinit var sessionsDir: File
    private lateinit var sessionPersistenceExecutor: BlockingScheduledExecutorService
    private var orchestratorStartTimeMs: Long = 0

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val maxDurationMs = TimeUnit.MINUTES.toMillis(10)
    private val inactivityMs = TimeUnit.MINUTES.toMillis(5)

    @Before
    fun setUp() {
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        startupClassifier = StartupClassifierImpl()
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
    }

    @Test
    fun `test initial behavior in background`() {
        createOrchestrator(ProcessState.Background)
        assertEquals(orchestrator, appStateTracker.listeners.single())
        assertEquals(0, payloadCollator.sessionCount.get())
        assertEquals(1, payloadCollator.baCount.get())
        assertEquals(sessionTracker.getActiveSessionPartId(), currentSessionPartSpan.getId())
        assertEquals(0, persistedPartCount())
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
        assertEquals(1, fakeDataSource.enableDataCaptureCount)
        with(checkNotNull(activeUserSession())) {
            assertEquals(1L, userSessionNumber)
            assertNull(isBackgroundOnly)
            assertNull(startupClassifier.startupType())
        }
    }

    @Test
    fun `test initial behavior in foreground`() {
        createOrchestrator(ProcessState.Foreground)
        assertEquals(orchestrator, appStateTracker.listeners.single())
        assertEquals(1, payloadCollator.sessionCount.get())
        assertEquals(0, payloadCollator.baCount.get())
        assertEquals(sessionTracker.getActiveSessionPartId(), currentSessionPartSpan.getId())
        assertEquals(0, persistedPartCount())
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
        assertEquals(1, fakeDataSource.enableDataCaptureCount)
        // starting in fg produces user session
        assertNotNull(orchestrator.currentUserSession())
    }

    @Test
    fun `test on foreground call after starting in background`() {
        createOrchestrator(ProcessState.Background)
        clock.tick()
        val foregroundTime = clock.now()
        val sessionPartSpan = currentSessionPartSpan.sessionPartSpan
        val initialUserSession = activeUserSession()
        orchestrator.onForeground()
        assertEquals(1, fakeDataSource.enableDataCaptureCount)
        validateSession(
            sessionPartSpan = sessionPartSpan,
            endTimeMs = foregroundTime,
            endType = LifeEventType.BkgndState,
        )
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
        with(checkNotNull(activeUserSession())) {
            assertEquals(initialUserSession.userSessionId, userSessionId)
            assertEquals(false, isBackgroundOnly)
        }
    }

    @Test
    fun `test on background call after starting in foreground`() {
        createOrchestrator(ProcessState.Foreground)
        clock.tick()
        val backgroundTime = clock.now()
        val sessionPartSpan = currentSessionPartSpan.sessionPartSpan
        orchestrator.onBackground()
        validateSession(
            sessionPartSpan = sessionPartSpan,
            endTimeMs = backgroundTime,
            endType = LifeEventType.State,
        )
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
    }

    @Test
    fun `saved background activity save overridden after is sent`() {
        assumeTrue(persistenceMode == PersistenceMode.SingleFile)
        createOrchestrator(ProcessState.Background)
        clock.tick()
        orchestrator.onSessionDataUpdate()
        sessionCacheExecutor.runCurrentlyBlocked()
        assertEquals(1, store.cachedSessionPartPayloads.size)
        orchestrator.onForeground()
        clock.tick()
        orchestrator.onBackground()
        assertEquals(1, store.cachedSessionPartPayloads.size)
        assertEquals(2, store.storedSessionPartPayloads.size)
    }

    @Test
    fun `background activity save invoked after ending will not save it again`() {
        createOrchestrator(ProcessState.Background)
        clock.tick()
        orchestrator.onForeground()
        clock.tick()
        assertEquals(1, persistedPartCount())
        sessionCacheExecutor.runCurrentlyBlocked()
        assertEquals(1, persistedPartCount())
    }

    @Test
    fun `saved session overridden after it is sent`() {
        assumeTrue(persistenceMode == PersistenceMode.SingleFile)
        createOrchestrator(ProcessState.Foreground)
        clock.tick()
        sessionCacheExecutor.runCurrentlyBlocked()
        assertEquals(1, store.cachedSessionPartPayloads.size)
        orchestrator.onBackground()
        clock.tick()
        assertEquals(1, store.cachedSessionPartPayloads.size)
        assertEquals(1, store.storedSessionPartPayloads.size)
    }

    @Test
    fun `session save invoked after ending will not save it again`() {
        createOrchestrator(ProcessState.Foreground)
        clock.tick()
        orchestrator.onBackground()
        clock.tick()
        assertEquals(1, persistedPartCount())
        sessionCacheExecutor.runCurrentlyBlocked()
        assertEquals(1, persistedPartCount())
    }

    @Test
    fun `end session with manual in foreground`() {
        val stateStore = FakePersistedSdkStateStore()
        createOrchestrator(ProcessState.Foreground, stateStoreOverride = stateStore)
        val firstUserSession = activeUserSession()
        clock.tick(10000)
        val endTimeMs = clock.now()
        val sessionPartSpan = currentSessionPartSpan.sessionPartSpan
        val writesBeforeEnd = stateStore.writeSoonCount
        orchestrator.endSessionWithManual()
        validateSession(
            sessionPartSpan = sessionPartSpan,
            endTimeMs = endTimeMs,
            endType = LifeEventType.Manual,
        )
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())

        // the user session that replaces the ended one is written soon, so that the next launch doesn't continue the ended one
        assertNotEquals(firstUserSession.userSessionId, activeUserSession().userSessionId)
        assertEquals(writesBeforeEnd + 1, stateStore.writeSoonCount)
        assertEquals(0, stateStore.updatesSinceWriteSoon)
    }

    @Test
    fun `end session with manual in background rotates user session and stores payload`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )
        val firstUserSession = activeUserSession()

        clock.tick(1000)
        orchestrator.onBackground()
        val storedBefore = persistedPartCount()

        clock.tick(10000)
        orchestrator.endSessionWithManual()

        assertEquals(storedBefore + 1, persistedPartCount())
        val secondUserSession = activeUserSession()
        assertNotEquals(firstUserSession.userSessionId, secondUserSession.userSessionId)
    }

    @Test
    fun `backgrounding with background activity enabled does not cache empty crash envelope`() {
        createOrchestrator(ProcessState.Foreground)
        orchestrator.onBackground()
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
    }

    @Test
    fun `backgrounding with background activity disabled caches empty crash envelope`() {
        val stateStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = stateStore,
        )
        val foregroundSession = activeUserSession()

        // past its max duration, so backgrounding replaces it with a background-only user session, with no part to write it with
        clock.tick(maxDurationMs + 1)
        orchestrator.onBackground()
        assertEquals(1, store.cachedEmptyCrashPayloads.size)
        assertNotEquals(foregroundSession.userSessionId, activeUserSession().userSessionId)
        assertEquals(true, checkNotNull(stateStore.state.userSession).isBackgroundOnly)
        // one for the user session the SDK started with, one for its replacement
        assertEquals(2, stateStore.writeSoonCount)
    }

    @Test
    fun `foregrounding with background activity disabled does not cache empty crash envelope`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = FakeConfigService(config = backgroundActivityConfig(false)),
        )
        orchestrator.onForeground()
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
    }

    @Test
    fun `test manual session end disabled for session gating`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = FakeConfigService(
                config = persistenceConfig(),
                sessionBehavior = FakeUserSessionBehavior(sessionControlEnabled = true),
            ),
        )

        clock.tick(10000)
        assertEquals(1, payloadCollator.sessionCount.get())
        orchestrator.endSessionWithManual()
        assertEquals(1, payloadCollator.sessionCount.get())
        assertEquals(0, persistedPartCount())
    }

    @Test
    fun `ending session manually above time threshold succeeds`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = FakeConfigService(config = persistenceConfig()),
        )
        clock.tick(10000)
        assertEquals(1, payloadCollator.sessionCount.get())
        orchestrator.endSessionWithManual()
        assertEquals(2, payloadCollator.sessionCount.get())
        assertTrue(persistedPartCount() > 0)
    }

    @Test
    fun `first manual end always succeeds regardless of time since session start`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = FakeConfigService(config = persistenceConfig()),
        )
        clock.tick(1000)

        orchestrator.endSessionWithManual()
        assertEquals(2, payloadCollator.sessionCount.get())
        assertTrue(persistedPartCount() > 0)
    }

    @Test
    fun `cool-off window is measured from last manual end`() {
        val maxDuration = 2000L
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(customMaxSessionDurationMs = maxDuration),
        )

        // first manual end
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        val sessionAfterManualEnd = activeUserSession()

        // max duration exceeded
        runTimerThread(maxDuration)
        val sessionAfterRollover = activeUserSession()
        assertNotEquals(sessionAfterManualEnd.userSessionId, sessionAfterRollover.userSessionId)

        // 5001ms since last manual end should be allowed
        clock.tick(3001)
        orchestrator.endSessionWithManual()
        val sessionAfterSecondManual = activeUserSession()
        assertNotEquals(sessionAfterRollover.userSessionId, sessionAfterSecondManual.userSessionId)
    }

    @Test
    fun `rate limit of manual end`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = FakeConfigService(config = persistenceConfig()),
        )

        clock.tick(10000)
        orchestrator.endSessionWithManual()
        orchestrator.endSessionWithManual()
        assertEquals(2, payloadCollator.sessionCount.get())

        clock.tick(4000)
        orchestrator.endSessionWithManual()

        clock.tick(2000)
        orchestrator.endSessionWithManual()
        assertEquals(3, payloadCollator.sessionCount.get())
    }

    @Test
    fun `ending session manually when no session exists does not start a new session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = FakeConfigService(config = persistenceConfig()),
        )
        clock.tick(1000)
        orchestrator.endSessionWithManual()
        assertEquals(0, payloadCollator.baCount.get())
    }

    @Test
    fun `end with crash in background`() {
        createOrchestrator(ProcessState.Background)
        orchestrator.handleCrash("crashId")
        assertEquals("crashId", destination.attributes[EmbSessionAttributes.EMB_CRASH_ID])
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
    }

    @Test
    fun `end with crash in foreground`() {
        createOrchestrator(ProcessState.Foreground)
        orchestrator.handleCrash("crashId")
        assertEquals("crashId", destination.attributes[EmbSessionAttributes.EMB_CRASH_ID])
        assertTrue(store.cachedEmptyCrashPayloads.isEmpty())
    }

    @Test
    fun `periodic caching started with initial session`() {
        assumeTrue(persistenceMode == PersistenceMode.SingleFile)
        createOrchestrator(ProcessState.Foreground)
        assertEquals(0, store.cachedSessionPartPayloads.size)
        sessionCacheExecutor.runCurrentlyBlocked()
        assertEquals(1, store.cachedSessionPartPayloads.size)
    }

    @Test
    fun `test session part span cold start`() {
        createOrchestrator(ProcessState.Background)
        orchestrator.onForeground()
        assertTrue(persistedPartCount() > 0)
    }

    @Test
    fun `test session part span non cold start`() {
        createOrchestrator(ProcessState.Background)
        orchestrator.onForeground()
        orchestrator.onBackground()
        assertTrue(persistedPartCount() > 0)
    }

    @Test
    fun `test session part span with crash`() {
        createOrchestrator(ProcessState.Background)
        orchestrator.onForeground()
        orchestrator.handleCrash("my-crash-id")
        assertTrue(persistedPartCount() > 0)
    }

    @Test
    fun `user session last activity time is updated every minute for default inactivity timeout`() {
        val stateStore = FakePersistedSdkStateStore()
        createOrchestrator(startingProcessState = ProcessState.Foreground, stateStoreOverride = stateStore)
        val initial = activeUserSession().lastActivityMs
        val writesSoon = stateStore.writeSoonCount

        clock.tick(59_000)
        inactivityWorkerExecutor.runCurrentlyBlocked()
        assertEquals(initial, activeUserSession().lastActivityMs)

        clock.tick(2_000)
        inactivityWorkerExecutor.runCurrentlyBlocked()
        assertEquals(clock.now(), activeUserSession().lastActivityMs)

        // the next launch restores the same user session either way, so the activity update is left to the batch
        assertEquals(clock.now(), checkNotNull(stateStore.state.userSession).lastActivityMs)
        assertEquals(writesSoon, stateStore.writeSoonCount)
        assertEquals(1, stateStore.updatesSinceWriteSoon)
    }

    @Test
    fun `user session last activity time is updated every 20s for short inactivity timeouts`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(customInactivityTimeoutMs = 60_000L),
        )
        val initial = activeUserSession().lastActivityMs

        clock.tick(19_000L)
        inactivityWorkerExecutor.runCurrentlyBlocked()
        assertEquals(initial, activeUserSession().lastActivityMs)

        clock.tick(2_000L)
        inactivityWorkerExecutor.runCurrentlyBlocked()
        assertEquals(clock.now(), activeUserSession().lastActivityMs)
    }

    @Test
    fun `user session last activity time keeps updating after an update fails`() {
        var failWrites = false
        val backing = FakePersistedSdkStateStore()
        val flakyStore = object : PersistedSdkStateStore by backing {
            override fun update(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState {
                check(!failWrites) { "simulated write failure" }
                return backing.update(action)
            }
        }
        createOrchestrator(startingProcessState = ProcessState.Foreground, stateStoreOverride = flakyStore)

        failWrites = true
        clock.tick(61_000)
        inactivityWorkerExecutor.runCurrentlyBlocked()

        failWrites = false
        clock.tick(61_000)
        inactivityWorkerExecutor.runCurrentlyBlocked()
        assertEquals(clock.now(), activeUserSession().lastActivityMs)
        assertEquals(listOf(SdkErrorType.UserSessionTimerFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `user session last activity time does not update when app in the background`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = FakeConfigService(
                config = backgroundActivityConfig(true),
            ),
        )
        orchestrator.onBackground()
        val backgroundedAt = activeUserSession().lastActivityMs
        clock.tick(2 * 60_000L)
        orchestrator.onSessionDataUpdate()
        inactivityWorkerExecutor.runCurrentlyBlocked()
        assertEquals(backgroundedAt, activeUserSession().lastActivityMs)
    }

    @Test
    fun `user session max duration boundary`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val first = activeUserSession()
        assertEquals(1L, first.userSessionNumber)
        assertEquals(1, first.partIndex)
        assertEquals(TimeUnit.MILLISECONDS.toSeconds(maxDurationMs), first.maxDurationSecs)
        assertEquals(TimeUnit.MILLISECONDS.toSeconds(inactivityMs), first.inactivityTimeoutSecs)
        assertNotNull(first.userSessionId)

        // within max duration — user session stays the same
        clock.tick(maxDurationMs)
        orchestrator.onBackground()
        orchestrator.onForeground()
        val repeat = activeUserSession()
        assertEquals(first.userSessionId, repeat.userSessionId)
        assertEquals(3, repeat.partIndex)

        // exceeds max duration in the background, so the user session that will be created for the new part will be background-only
        clock.tick(1)
        orchestrator.onBackground()

        val backgroundOnlySession = activeUserSession()
        assertNotEquals(first.userSessionId, backgroundOnlySession.userSessionId)
        assertEquals(2L, backgroundOnlySession.userSessionNumber)
        assertEquals(true, backgroundOnlySession.isBackgroundOnly)

        // foregrounding ends the background-only user session and starts a regular one
        orchestrator.onForeground()
        val second = activeUserSession()
        assertNotEquals(backgroundOnlySession.userSessionId, second.userSessionId)
        assertEquals(3L, second.userSessionNumber)
        assertEquals(false, second.isBackgroundOnly)
        assertEquals(1, second.partIndex)
    }

    @Test
    fun `user session manual end`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
        )

        val first = activeUserSession()
        assertEquals(1L, first.userSessionNumber)
        assertEquals(1, first.partIndex)

        // manual end always terminates and starts a new user session
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        val second = activeUserSession()
        assertEquals(2L, second.userSessionNumber)
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(1, second.partIndex)
    }

    @Test
    fun `part index increments within user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        assertEquals(1, activeUserSession().partIndex)

        orchestrator.onBackground()
        assertEquals(2, activeUserSession().partIndex)

        orchestrator.onForeground()
        assertEquals(3, activeUserSession().partIndex)

        // new user session resets part index to 1
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        assertEquals(1, activeUserSession().partIndex)
    }

    @Test
    fun `user session ordinal persistence`() {
        val sharedOrdinalStore = FakeOrdinalStore()

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            ordinalStoreOverride = sharedOrdinalStore,
        )
        assertEquals(1L, activeUserSession().userSessionNumber)

        // New orchestrator with shared ordinal store but fresh metadata store
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            ordinalStoreOverride = sharedOrdinalStore,
            stateStoreOverride = FakePersistedSdkStateStore(),
        )
        assertEquals(2L, activeUserSession().userSessionNumber)
    }

    @Test
    fun `user session metadata attributes`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
        )

        val session = activeUserSession()
        val attrs = session.attributes
        assertEquals(session.startTimeMs, attrs[EmbSessionAttributes.EMB_USER_SESSION_START_TS])
        assertEquals(session.userSessionId, attrs[EmbSessionAttributes.EMB_USER_SESSION_ID])
        assertEquals(session.userSessionNumber, attrs[EmbSessionAttributes.EMB_USER_SESSION_NUMBER])
        assertEquals(session.maxDurationSecs, attrs[EmbSessionAttributes.EMB_USER_SESSION_MAX_DURATION_SECONDS])
        assertEquals(session.inactivityTimeoutSecs, attrs[EmbSessionAttributes.EMB_USER_SESSION_INACTIVITY_TIMEOUT_SECONDS])
    }

    @Test
    fun `restores active session from metadata store`() {
        val prePopulated = storeWithUserSession(userSessionId = "restored-id", userSessionNumber = 7L)

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = prePopulated,
        )

        val session = activeUserSession()
        assertEquals("restored-id", session.userSessionId)
        assertEquals(7L, session.userSessionNumber)
        assertEquals(2, session.partIndex)
    }

    @Test
    fun `exception in loadPersistedUserSession falls back to NoActiveSession`() {
        val throwingStore = object : PersistedSdkStateStore by FakePersistedSdkStateStore() {
            override fun snapshot(): PersistedSdkState = error("simulated store failure")
        }

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = throwingStore,
        )
        assertNotNull(orchestrator.currentUserSession())
    }

    @Test
    fun `previous session beyond max duration from metadata store`() {
        val expiredStore = storeWithUserSession(userSessionId = "old-id", startTimeMs = 0L, userSessionNumber = 3L)

        clock.tick(maxDurationMs)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = expiredStore,
        )

        // Expired session is discarded; a fresh user session is created instead
        val session = activeUserSession()
        assertNotEquals("old-id", session.userSessionId)
    }

    @Test
    fun `process killed in background after inactivity timeout - new user session on restart`() {
        val store = storeWithUserSession(userSessionId = "bg-killed-id", partIndex = 2)

        // simulate process restart after inactivity timeout
        clock.tick(inactivityMs + 1)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = store,
        )

        val session = activeUserSession()
        assertNotEquals("bg-killed-id", session.userSessionId)
    }

    @Test
    fun `process killed in background before inactivity timeout - session is restored`() {
        val store = storeWithUserSession(userSessionId = "bg-killed-id", partIndex = 2)

        // simulate process restart before inactivity timeout
        clock.tick(inactivityMs - 1)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = store,
        )

        val session = activeUserSession()
        assertEquals("bg-killed-id", session.userSessionId)
    }

    @Test
    fun `session is persisted when started`() {
        val freshStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = freshStore,
        )

        val session = activeUserSession()
        val stored = checkNotNull(freshStore.state.userSession)
        assertEquals(session.userSessionId, stored.userSessionId)
        assertEquals(session.startTimeMs, stored.startTimeMs)
        assertEquals(session.userSessionNumber, stored.userSessionNumber)
    }

    @Test
    fun `store is overridden for new user session`() {
        val sharedStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = sharedStore,
        )

        val firstId = activeUserSession().userSessionId
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        val secondId = activeUserSession().userSessionId
        assertNotEquals(firstId, secondId)

        val stored = checkNotNull(sharedStore.state.userSession)
        assertEquals(secondId, stored.userSessionId)
    }

    @Test
    fun `crash does not advance user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
        )

        val initialId = activeUserSession().userSessionId
        orchestrator.handleCrash("crash-id")
        // crash does not produce a new session part, so user session is unchanged
        assertEquals(initialId, orchestrator.currentUserSession()?.userSessionId)
    }

    @Test
    fun `persisted session uses stored max duration`() {
        val configMaxMs = TimeUnit.MINUTES.toMillis(5)
        val persistedMaxDurationMs = TimeUnit.MINUTES.toMillis(10)
        val persistedStore = storeWithUserSession(
            userSessionId = "persisted-id",
            userSessionNumber = 5L,
            persistedMaxDurationMs = persistedMaxDurationMs,
        )

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(customMaxSessionDurationMs = configMaxMs),
            stateStoreOverride = persistedStore,
        )

        // persisted 10-min duration used
        assertEquals("persisted-id", activeUserSession().userSessionId)

        // exceed duration
        clock.tick(TimeUnit.MINUTES.toMillis(11))
        orchestrator.onBackground()
        orchestrator.onForeground()
        val newSession = activeUserSession()
        assertNotEquals("persisted-id", newSession.userSessionId)
    }

    @Test
    fun `persisted inactivity timeout is adopted and new session reverts to config`() {
        val configInactivitySecs = TimeUnit.MINUTES.toSeconds(5)
        val persistedInactivitySecs = TimeUnit.MINUTES.toSeconds(10)
        val persistedStore = storeWithUserSession(
            userSessionId = "persisted-id",
            userSessionNumber = 3L,
            persistedInactivityTimeoutMs = TimeUnit.SECONDS.toMillis(persistedInactivitySecs),
        )

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(
                customInactivityTimeoutMs = TimeUnit.SECONDS.toMillis(configInactivitySecs),
            ),
            stateStoreOverride = persistedStore,
        )

        // restored session retains persisted inactivity timeout
        val restored = activeUserSession()
        assertEquals("persisted-id", restored.userSessionId)
        assertEquals(persistedInactivitySecs, restored.inactivityTimeoutSecs)

        // new session should use current config inactivity timeout
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        val newSession = activeUserSession()
        assertNotEquals("persisted-id", newSession.userSessionId)
        assertEquals(configInactivitySecs, newSession.inactivityTimeoutSecs)
    }

    @Test
    fun `clock shifted backwards discards restored session`() {
        val store = storeWithUserSession(
            userSessionId = "future-id",
            startTimeMs = clock.now() + 1_000L,
            userSessionNumber = 5L,
        )

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
            stateStoreOverride = store,
        )

        val session = activeUserSession()
        assertNotEquals("future-id", session.userSessionId)

        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `clock shifted backwards during new session part terminates and restarts user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val first = activeUserSession()
        assertEquals(1L, first.userSessionNumber)

        clock.setCurrentTime(first.startTimeMs - 1_000L)
        orchestrator.onBackground()

        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(2L, second.userSessionNumber)
        assertEquals(1, second.partIndex)
        assertEquals(true, second.isBackgroundOnly)

        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `exceeding inactivity timeout creates a background-only user session that ends on foreground`() {
        val stateStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = stateStore,
        )

        val firstSession = activeUserSession()
        assertEquals(1L, firstSession.userSessionNumber)
        assertEquals(false, firstSession.isBackgroundOnly)

        // the user session the SDK started with is written soon, and so is the background part's index
        assertEquals(1, stateStore.writeSoonCount)
        orchestrator.onBackground()
        assertEquals(2, stateStore.writeSoonCount)

        // exceeds inactivity timeout. the user session ends and a background-only user session is created
        runTimerThread(inactivityMs)

        // the replacement user session is written soon, without waiting for the batch
        assertEquals(3, stateStore.writeSoonCount)
        val backgroundOnlySession = activeUserSession()
        assertNotEquals(firstSession.userSessionId, backgroundOnlySession.userSessionId)
        assertEquals(2L, backgroundOnlySession.userSessionNumber)
        assertEquals(true, backgroundOnlySession.isBackgroundOnly)

        // check that a background-only user session won't time out due to inactivity - it's already considered to be inactive
        runTimerThread(inactivityMs * 10)
        assertEquals(backgroundOnlySession.userSessionId, activeUserSession().userSessionId)

        // foregrounding ends the background-only user session and starts a regular one
        orchestrator.onForeground()

        val sessionAfterFg = activeUserSession()
        assertNotEquals(backgroundOnlySession.userSessionId, sessionAfterFg.userSessionId)
        assertEquals(3L, sessionAfterFg.userSessionNumber)
        assertEquals(false, sessionAfterFg.isBackgroundOnly)
        assertEquals(4, stateStore.writeSoonCount)

        // a regular user session will survive a foregrounding if it's within the inactivity grace period, and each new part's
        // index is written soon
        orchestrator.onBackground()
        clock.tick(1000)
        orchestrator.onForeground()
        assertEquals(sessionAfterFg.userSessionId, activeUserSession().userSessionId)
        assertEquals(6, stateStore.writeSoonCount)
    }

    @Test
    fun `inactivity timeout not exceeded keeps existing user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundDisabledConfigService(),
        )

        val firstSession = activeUserSession()
        assertEquals(1L, firstSession.userSessionNumber)

        orchestrator.onBackground()

        // foreground before timer fires — timer is cancelled, same user session continues
        clock.tick(inactivityMs - 1)
        orchestrator.onForeground()
        clock.tick(inactivityMs + 1)

        val sessionAfterForeground = activeUserSession()
        assertEquals(firstSession.userSessionId, sessionAfterForeground.userSessionId)
        assertEquals(1L, sessionAfterForeground.userSessionNumber)
    }

    @Test
    fun `inactivity deadline elapsed before timer fires still creates new user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundDisabledConfigService(),
        )

        val firstSession = activeUserSession()
        assertEquals(1L, firstSession.userSessionNumber)

        orchestrator.onBackground()

        // deadline passes but the timer callback has NOT fired yet (simulates a race)
        clock.tick(inactivityMs + 1)

        orchestrator.onForeground()

        val secondSession = activeUserSession()
        assertNotEquals(firstSession.userSessionId, secondSession.userSessionId)
        assertEquals(2L, secondSession.userSessionNumber)
    }

    @Test
    fun `user session start time matches initial session part start time`() {
        createOrchestrator(ProcessState.Foreground)
        val userSession = activeUserSession()
        val sessionPart = checkNotNull(sessionTracker.getActiveSessionPart())
        assertEquals(userSession.startTimeMs, sessionPart.startTime)
    }

    @Test
    fun `user session start time matches session part start time after manual end`() {
        createOrchestrator(ProcessState.Foreground)
        clock.tick(5000)
        orchestrator.endSessionWithManual()
        val userSession = activeUserSession()
        val sessionPart = checkNotNull(sessionTracker.getActiveSessionPart())
        assertEquals(userSession.startTimeMs, sessionPart.startTime)
    }

    @Test
    fun `initial session part creates a session part directory`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())

        val directory = sessionPartDirs().single()
        assertEquals(sessionTracker.getActiveSessionPartId(), directory.sessionPartId)
        assertEquals(activeUserSession().userSessionId, directory.userSessionId)
        assertEquals(orchestratorStartTimeMs, directory.timestamp)
        assertNoSdkErrors()
    }

    @Test
    fun `each new session part creates its own directory`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        val partIds = mutableListOf(checkNotNull(sessionTracker.getActiveSessionPartId()))

        clock.tick(10000)
        orchestrator.onBackground()
        partIds.add(checkNotNull(sessionTracker.getActiveSessionPartId()))

        clock.tick(10000)
        orchestrator.onForeground()
        partIds.add(checkNotNull(sessionTracker.getActiveSessionPartId()))

        val directories = sessionPartDirs()
        assertEquals(partIds, directories.map(SessionPartDirectory::sessionPartId))
        assertEquals(3, directories.map(SessionPartDirectory::dirName).distinct().size)
        assertNoSdkErrors()
    }

    @Test
    fun `no session part directory is created when multi file persistence is disabled`() {
        assumeTrue(persistenceMode == PersistenceMode.SingleFile)
        createOrchestrator(ProcessState.Foreground)
        clock.tick(10000)
        orchestrator.onBackground()

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertNoSdkErrors()
    }

    @Test
    fun `no session part directory is created when a new session part is not started`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        val configService = multiFilePersistenceConfigService(backgroundActivity = false)
        createOrchestrator(ProcessState.Foreground, configService)
        val initial = sessionPartDirs().single()

        clock.tick(10000)
        orchestrator.onBackground()

        assertEquals(listOf(initial), sessionPartDirs())
        assertNoSdkErrors()
    }

    @Test
    fun `crash does not create a session part directory`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        val initial = sessionPartDirs().single()

        clock.tick(10000)
        orchestrator.handleCrash("crash-id")

        assertEquals(listOf(initial), partDirs())
        assertNoSdkErrors()
    }

    @Test
    fun `the session part span is rewritten with its end time when the part ends`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        val first = checkNotNull(sessionTracker.getActiveSessionPartId())
        clock.tick(10000)
        orchestrator.onBackground()
        val second = checkNotNull(sessionTracker.getActiveSessionPartId())

        assertEquals(clock.now().millisToNanos(), sessionSpanIn(first)?.end_time_unix_nano)
        assertNull(sessionSpanIn(second)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a crash rewrites the session part span with its end time before the process dies`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        val sessionPartId = checkNotNull(sessionTracker.getActiveSessionPartId())
        clock.tick(10000)
        orchestrator.handleCrash("crash-id")

        assertEquals(clock.now().millisToNanos(), sessionSpanOnDisk(sessionPartId)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a session part that ends without a new part starting still records its end time`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        val configService = multiFilePersistenceConfigService(backgroundActivity = false)
        createOrchestrator(ProcessState.Foreground, configService)
        val sessionPartId = checkNotNull(sessionTracker.getActiveSessionPartId())
        clock.tick(10000)
        orchestrator.onBackground()

        assertNull(sessionTracker.getActiveSessionPartId())
        assertEquals(clock.now().millisToNanos(), sessionSpanIn(sessionPartId)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `the single-file store does not receive a session part when multi file persistence is enabled`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        val sessionPartId = checkNotNull(sessionTracker.getActiveSessionPartId())
        clock.tick(10000)
        orchestrator.onBackground()

        assertEquals(emptyList<Any>(), store.storedSessionPartPayloads)
        assertTrue(sessionPartDirs().any { it.sessionPartId == sessionPartId })
        assertNoSdkErrors()
    }

    @Test
    fun `no session part envelope is assembled when multi file persistence is enabled`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        val sessionPartId = checkNotNull(sessionTracker.getActiveSessionPartId())
        clock.tick(10000)
        orchestrator.onBackground()

        assertEquals(0, payloadCollator.finalEnvelopeCount)
        assertEquals(1, payloadCollator.endedWithoutEnvelopeCount)
        assertEquals(clock.now().millisToNanos(), sessionSpanIn(sessionPartId)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a session part envelope is assembled when multi file persistence is disabled`() {
        assumeTrue(persistenceMode == PersistenceMode.SingleFile)
        createOrchestrator(ProcessState.Foreground)
        clock.tick(10000)
        orchestrator.onBackground()

        assertEquals(1, payloadCollator.finalEnvelopeCount)
        assertEquals(0, payloadCollator.endedWithoutEnvelopeCount)
        assertEquals(1, store.storedSessionPartPayloads.size)
        assertNoSdkErrors()
    }

    @Test
    fun `no periodic caching is started when multi file persistence is enabled`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        createOrchestrator(ProcessState.Foreground, multiFilePersistenceConfigService())
        assertEquals(0, sessionCacheExecutor.scheduledTasksCount())

        clock.tick(2000)
        sessionCacheExecutor.runCurrentlyBlocked()

        assertEquals(emptyList<Any>(), store.cachedSessionPartPayloads)
        assertNoSdkErrors()
    }

    private fun createOrchestrator(
        startingProcessState: ProcessState,
        configService: FakeConfigService =
            FakeConfigService(config = backgroundActivityConfig(true)),
        ordinalStoreOverride: OrdinalStore? = null,
        stateStoreOverride: PersistedSdkStateStore? = null,
        timersIgnoreCancel: Boolean = false,
    ) {
        store = FakePayloadStore()
        appStateTracker = FakeProcessStateTracker(startingProcessState)
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { initializeService(clock.now()) }
        destination = FakeTelemetryDestination()
        eventBus = EventBus(errorHandler)
        payloadCollator = FakePayloadMessageCollator(currentSessionPartSpan = currentSessionPartSpan)
        logEnvelopeSource = FakeLogEnvelopeSource()
        payloadFactory = PayloadFactoryImpl(
            payloadMessageCollator = payloadCollator,
            logEnvelopeSource = logEnvelopeSource,
            configService = configService,
            errorHandler = errorHandler,
        )
        userSessionPropertiesService = FakeUserSessionPropertiesService()
        sessionTracker = SessionPartTrackerImpl(
            activityManager = lazyOf<ActivityManager?>(null),
            errorHandler = errorHandler,
            versionChecker = FakeVersionChecker(true),
        )
        sessionCacheExecutor = BlockingScheduledExecutorService(clock, true)
        inactivityWorkerExecutor = BlockingScheduledExecutorService(clock, true)
        userSessionEventExecutor = BlockingScheduledExecutorService(clock, true)
        sessionPersistenceExecutor = BlockingScheduledExecutorService(clock, true)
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

        val sessionPartWriter = SessionPartWriterImpl(
            lazy { sessionsDir },
            BackgroundWorker(sessionPersistenceExecutor),
            configService,
            TestUuidSource(),
            clock,
            errorHandler,
            FakeEnvelopeResourceSource(),
            FakeEnvelopeMetadataSource(),
            currentSessionPartSpan,
            { emptyList() },
            FakeInternalTelemetryService(),
        )
        currentSessionPartSpan.onSessionSpanCompleted = { sessionPartWriter.onSpanCompleted(it) }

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
            BackgroundStartupSessionPartSpan(currentSessionPartSpan, configService, appStateTracker).apply { attach(eventBus) },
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
            BackgroundWorker(if (timersIgnoreCancel) CancelIgnoringExecutor(inactivityWorkerExecutor) else inactivityWorkerExecutor),
            BackgroundWorker(userSessionEventExecutor),
            TestUuidSource(),
            startupClassifier,
            sessionPartWriter,
        ).apply {
            attach()
            start()
            startDeliveringUserSessionEvents()
        }
        orchestratorStartTimeMs = clock.now()
        userSessionPropertiesService.addProperty("key", "value", PropertyScope.UserSession)
    }

    @Test
    fun `max duration timeout creates new session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val first = activeUserSession()
        assertEquals(1L, first.userSessionNumber)

        runTimerThread(maxDurationMs)

        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(2L, second.userSessionNumber)
    }

    @Test
    fun `max duration timer not scheduled when starting in background`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
        )
        val initialUserSession = activeUserSession()

        // The background-startup window elapses, so the task run on the thread should classify it as background-only.
        // It should still be the active one as there should be no timers that end it.
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        val current = activeUserSession()
        assertEquals(initialUserSession.userSessionId, current.userSessionId)
        assertEquals(true, current.isBackgroundOnly)
    }

    @Test
    fun `max duration timer cancelled on manual session end and rescheduled for new session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
        )

        val first = activeUserSession()
        assertEquals(1L, first.userSessionNumber)

        // manual end cancels the old timer and starts a new one
        clock.tick(10000)
        orchestrator.endSessionWithManual()
        val second = activeUserSession()
        assertEquals(2L, second.userSessionNumber)

        // old timer (from first session) fires but should be a no-op since the session changed
        runTimerThread()
        assertEquals(second.userSessionId, activeUserSession().userSessionId)

        // advance by the new session's full max duration and fire — now a new session should start
        runTimerThread(maxDurationMs)
        val third = activeUserSession()
        assertNotEquals(second.userSessionId, third.userSessionId)
        assertEquals(3L, third.userSessionNumber)
    }

    @Test
    fun `restored session schedules timer for remaining duration`() {
        val halfElapsed = maxDurationMs / 2
        val restoredStore = storeWithUserSession(
            userSessionId = "restored-id",
            startTimeMs = clock.now() - halfElapsed,
            lastActivityMs = clock.now(),
            userSessionNumber = 4L,
        )

        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = restoredStore,
        )

        val restored = activeUserSession()
        assertEquals("restored-id", restored.userSessionId)

        // advance to just before the remaining window expires — session should not rotate
        runTimerThread(halfElapsed - 1)
        assertEquals("restored-id", activeUserSession().userSessionId)

        // advance past the remaining window — timer fires, session rotates
        runTimerThread(1)
        val newSession = activeUserSession()
        assertNotEquals("restored-id", newSession.userSessionId)
    }

    @Test
    fun `max duration timer fires while backgrounded and rotates user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val first = activeUserSession()
        val storedBefore = persistedPartCount()

        // Background well before max duration, then sit in BG past max duration without coming back to FG.
        clock.tick(1_000)
        orchestrator.onBackground()

        runTimerThread(maxDurationMs)

        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(2L, second.userSessionNumber)
        assertEquals(1, second.partIndex)

        // created while backgrounded, so the new uer session is background-only
        assertEquals(true, second.isBackgroundOnly)

        // The session part created by the BG max-duration rotation must remain BG.
        val activePart = checkNotNull(sessionTracker.getActiveSessionPart())
        assertEquals(ProcessState.Background, activePart.processState)

        // Two extra parts are persisted: end of FG session at onBackground, and end of BG session at max-duration.
        assertEquals(storedBefore + 2, persistedPartCount())
    }

    @Test
    fun `manual session end in background with capture disabled terminates without creating a new user session or session part`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = sessionLimitsConfigService(),
        )
        val first = activeUserSession()

        clock.tick(1_000)
        orchestrator.onBackground()
        clock.tick(1_000)
        orchestrator.endSessionWithManual()

        assertNull(orchestrator.currentUserSession())
        assertNull(sessionTracker.getActiveSessionPart())

        orchestrator.onForeground()
        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(first.userSessionNumber + 1, second.userSessionNumber)
        assertEquals(false, second.isBackgroundOnly)
    }

    @Test
    fun `inactivity timer fires in background with capture disabled terminates without a phantom user session`() {
        val stateStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = stateStore,
        )
        val first = activeUserSession()

        clock.tick(1_000)
        orchestrator.onBackground()
        val writesBeforeTimeout = stateStore.writeSoonCount

        runTimerThread(inactivityMs)

        assertNull(orchestrator.currentUserSession())
        assertNull(sessionTracker.getActiveSessionPart())

        // the cleared user session is written soon, though no part starts to write it with
        assertNull(stateStore.state.userSession)
        assertEquals(writesBeforeTimeout + 1, stateStore.writeSoonCount)
        assertEquals(0, stateStore.updatesSinceWriteSoon)

        orchestrator.onForeground()
        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(first.userSessionNumber + 1, second.userSessionNumber)
        assertEquals(false, second.isBackgroundOnly)
    }

    @Test
    fun `max duration timer not cancelled when transitioning to background`() {
        // Long inactivity so it can't fire before the max-duration timer and confound the result.
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = FakeConfigService(
                config = backgroundActivityConfig(true),
                sessionBehavior = FakeUserSessionBehavior(
                    maxSessionDurationMs = maxDurationMs,
                    sessionInactivityTimeoutMs = maxDurationMs * 4,
                ),
            ),
        )

        val first = activeUserSession()

        clock.tick(maxDurationMs / 2)
        orchestrator.onBackground()

        // advance past the max duration
        runTimerThread(maxDurationMs / 2 + 1)

        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        assertEquals(2L, second.userSessionNumber)
    }

    @Test
    fun `max duration timer not rescheduled when foregrounding before it has fired`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val first = activeUserSession()

        // Multiple FG/BG transitions before max duration must NOT re-schedule the timer.
        // A leaked timer would fire twice and rotate the user session prematurely.
        repeat(3) {
            clock.tick(maxDurationMs / 8)
            orchestrator.onBackground()
            clock.tick(maxDurationMs / 8)
            orchestrator.onForeground()
        }

        // Now advance past the original max-duration deadline and let the timer fire.
        runTimerThread(maxDurationMs)

        val second = activeUserSession()
        assertNotEquals(first.userSessionId, second.userSessionId)
        // Exactly one rotation: number 2, not 3+.
        assertEquals(2L, second.userSessionNumber)
    }

    @Test
    fun `max duration timer not scheduled for user session started in background`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        // trigger inactivity timeout to create new user session
        orchestrator.onBackground()
        runTimerThread(inactivityMs + 1)

        val rotatedInBg = activeUserSession()
        assertEquals(2L, rotatedInBg.userSessionNumber)
        assertEquals(1, rotatedInBg.partIndex)

        // tick past max duration threshold
        runTimerThread(maxDurationMs * 2)

        val current = activeUserSession()
        assertEquals(rotatedInBg.userSessionId, current.userSessionId)
        assertEquals(2L, current.userSessionNumber)
    }

    @Test
    fun `inactivity timer scheduled near end of FG session does not rotate BG session created by max duration`() {
        // Reproduces the screenshot scenario: inactivity < max-duration, user is FG for most of the session,
        // briefly backgrounds shortly before max-duration. Max-duration then fires in BG and rotates the user
        // session. The inactivity timer scheduled by the late onBackground anchors on the to-be-terminated
        // session — if it survives, it incorrectly rotates the freshly-created BG session.
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )
        val first = activeUserSession()

        // Stay FG until just before max-duration, then background.
        val bgGapMs = inactivityMs / 4
        clock.tick(maxDurationMs - bgGapMs)
        orchestrator.onBackground()

        // Advance to max-duration; it fires in BG and rotates the user session.
        runTimerThread(bgGapMs + 1)

        val rotated = activeUserSession()
        assertNotEquals(first.userSessionId, rotated.userSessionId)
        assertEquals(2L, rotated.userSessionNumber)

        // Advance well past where the stale inactivity timer would have fired. A leaked timer would
        // rotate the BG session a second time and bump userSessionNumber to 3.
        runTimerThread(inactivityMs * 2)

        val current = activeUserSession()
        assertEquals(rotated.userSessionId, current.userSessionId)
        assertEquals(2L, current.userSessionNumber)
    }

    @Test
    fun `only background-only user session carries the marker attribute in its metadata`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val regular = activeUserSession()
        assertFalse(regular.attributes.containsKey(EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART))

        orchestrator.onBackground()
        runTimerThread(inactivityMs)

        val backgroundOnlySession = activeUserSession()
        assertEquals(true, backgroundOnlySession.isBackgroundOnly)
        assertEquals("1", backgroundOnlySession.attributes[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])
    }

    @Test
    fun `manual end while in background creates a background-only user session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        val first = activeUserSession()

        clock.tick(1000)
        orchestrator.onBackground()
        clock.tick(1000)
        orchestrator.endSessionWithManual()

        val backgroundOnlySession = activeUserSession()
        assertNotEquals(first.userSessionId, backgroundOnlySession.userSessionId)
        assertEquals(true, backgroundOnlySession.isBackgroundOnly)

        orchestrator.onForeground()
        val regular = activeUserSession()
        assertNotEquals(backgroundOnlySession.userSessionId, regular.userSessionId)
        assertEquals(false, regular.isBackgroundOnly)
    }

    @Test
    fun `restored background user session is reused when process starts in background`() {
        val store = storeWithUserSession(
            userSessionId = "bg-session-id",
            isBackgroundOnly = true,
        )

        // Starting with the clock beyond the inactivity time should not result in a new background only session
        clock.tick(inactivityMs * 1)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        val restored = activeUserSession()
        assertEquals("bg-session-id", restored.userSessionId)
        assertEquals(true, restored.isBackgroundOnly)

        orchestrator.onForeground()
        val regular = activeUserSession()
        assertNotEquals("bg-session-id", regular.userSessionId)
        assertEquals(false, regular.isBackgroundOnly)
    }

    @Test
    fun `restored background user session past max duration is discarded`() {
        val store = storeWithUserSession(
            userSessionId = "bg-session-id",
            isBackgroundOnly = true,
        )

        clock.tick(maxDurationMs + 1)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        // the expired session is not restored - a new unclassified one is active instead
        val initialUserSession = activeUserSession()
        assertNotEquals("bg-session-id", initialUserSession.userSessionId)
        assertNull(initialUserSession.isBackgroundOnly)

        // Foregrounding turns that new session into a regular, not background-only one
        orchestrator.onForeground()
        val regular = activeUserSession()
        assertEquals(initialUserSession.userSessionId, regular.userSessionId)
        assertEquals(false, regular.isBackgroundOnly)
    }

    @Test
    fun `restored background user session is replaced when process starts in foreground`() {
        val store = storeWithUserSession(
            userSessionId = "bg-session-id",
            isBackgroundOnly = true,
        )

        clock.tick(1000)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        val session = activeUserSession()
        assertNotEquals("bg-session-id", session.userSessionId)
        assertEquals(false, session.isBackgroundOnly)
    }

    @Test
    fun `userSessionRestoreDecision is terminated with max duration reason when a regular session is over max duration`() {
        val store = storeWithUserSession(userSessionId = "expired-id", isBackgroundOnly = false)
        clock.tick(maxDurationMs + 1)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        assertEquals(
            UserSessionRestoreDecision.Terminated(
                userSessionId = "expired-id",
                backgroundOnly = false,
                reason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            ),
            orchestrator.userSessionRestoreDecision,
        )
    }

    @Test
    fun `userSessionRestoreDecision is terminated with inactivity reason when a regular session is inactive`() {
        val store = storeWithUserSession(userSessionId = "inactive-id", isBackgroundOnly = false)
        clock.tick(inactivityMs + 1)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        assertEquals(
            UserSessionRestoreDecision.Terminated(
                userSessionId = "inactive-id",
                backgroundOnly = false,
                reason = EmbUserSessionTerminationReasonValues.INACTIVITY,
            ),
            orchestrator.userSessionRestoreDecision,
        )
    }

    @Test
    fun `userSessionRestoreDecision is terminated and background-only when a background-only session is over max duration`() {
        val store = storeWithUserSession(userSessionId = "bg-expired", isBackgroundOnly = true)
        clock.tick(maxDurationMs + 1)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        assertEquals(
            UserSessionRestoreDecision.Terminated(
                userSessionId = "bg-expired",
                backgroundOnly = true,
                reason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            ),
            orchestrator.userSessionRestoreDecision,
        )
    }

    @Test
    fun `userSessionRestoreDecision is restored for a continued regular session`() {
        val store = storeWithUserSession(userSessionId = "live-id", isBackgroundOnly = false)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        assertEquals("live-id", activeUserSession().userSessionId)
        assertEquals(
            UserSessionRestoreDecision.Restored(userSessionId = "live-id", backgroundOnly = false),
            orchestrator.userSessionRestoreDecision,
        )
    }

    @Test
    fun `userSessionRestoreDecision is restored and background-only for a continued background-only session`() {
        val store = storeWithUserSession(userSessionId = "bg-live", isBackgroundOnly = true)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        assertEquals("bg-live", activeUserSession().userSessionId)
        assertEquals(
            UserSessionRestoreDecision.Restored(userSessionId = "bg-live", backgroundOnly = true),
            orchestrator.userSessionRestoreDecision,
        )
    }

    @Test
    fun `userSessionRestoreDecision is null when there is no persisted session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )

        assertNull(orchestrator.userSessionRestoreDecision)
    }

    @Test
    fun `userSessionRestoreDecision is terminated with clock mismatch reason if the current timestamp is before the persisted session`() {
        val store = storeWithUserSession(userSessionId = "future-id", startTimeMs = clock.now() + 10_000L)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        assertEquals(
            UserSessionRestoreDecision.Terminated(
                userSessionId = "future-id",
                backgroundOnly = false,
                reason = EmbUserSessionTerminationReasonValues.CLOCK_MISMATCH,
            ),
            orchestrator.userSessionRestoreDecision,
        )
    }

    @Test
    fun `background-startup window elapsing resolves unclassified session to background-only`() {
        val stateStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = stateStore,
        )

        val initialUserSession = activeUserSession()
        assertNull(initialUserSession.isBackgroundOnly)
        assertNull(startupClassifier.startupType())
        assertNull(destination.attributes[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])

        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)

        with(checkNotNull(activeUserSession())) {
            assertEquals(initialUserSession.userSessionId, userSessionId)
            assertEquals(true, isBackgroundOnly)
            assertEquals(StartupType.Background, startupClassifier.startupType())
            assertEquals("1", destination.attributes[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])
        }
        assertEquals(0, currentSessionPartSpan.discardCount)
        // only the user session the SDK started with is written soon: it was already persisted as background-only, so the
        // classification is batched
        assertEquals(1, stateStore.writeSoonCount)

        // foregrounding ends the background-only session and starts a regular one
        orchestrator.onForeground()
        val regular = activeUserSession()
        assertNotEquals(initialUserSession.userSessionId, regular.userSessionId)
        assertEquals(false, regular.isBackgroundOnly)
        assertEquals(2, stateStore.writeSoonCount)
    }

    @Test
    fun `background-startup window elapsing with background capture off drops the session part span`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
        )
        assertNull(orchestrator.currentUserSession())

        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)

        assertNull(orchestrator.currentUserSession())
        assertEquals(StartupType.Background, startupClassifier.startupType())
        assertEquals(1, currentSessionPartSpan.discardCount)
        assertNull(currentSessionPartSpan.sessionPartSpan)
        assertNull(destination.attributes[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])

        // the launch's first activity is created before the foreground, and readies a session part span for it
        clock.tick(1000)
        eventBus.emit(ActivityLifecycle.PRE_CREATED, Activity())
        assertEquals(clock.now(), currentSessionPartSpan.sessionPartSpan?.getStartTimeMs())

        orchestrator.onForeground()
        assertEquals(false, activeUserSession().isBackgroundOnly)
        assertEquals(1, currentSessionPartSpan.discardCount)
        assertNull(destination.attributes[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])
    }

    @Test
    fun `with background capture off the window drops the session part span of a restored or manually ended user session`() {
        val restoredId = "restored-user-session"
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = storeWithUserSession(restoredId),
        )
        assertEquals(restoredId, activeUserSession().userSessionId)
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertEquals(1, currentSessionPartSpan.discardCount)
        with(activeUserSession()) {
            assertEquals(restoredId, userSessionId)
            assertEquals(false, isBackgroundOnly)
        }
        assertNull(startupClassifier.startupType())

        startupClassifier = StartupClassifierImpl()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
        )
        clock.tick(1000)
        orchestrator.endSessionWithManual()
        assertNull(orchestrator.currentUserSession())
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertEquals(1, currentSessionPartSpan.discardCount)
    }

    @Test
    fun `an activity created before the foreground keeps the session part span until it is destroyed without starting`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
        )
        val routing = Activity()
        eventBus.emit(ActivityLifecycle.CREATED, ActivityCreated(routing, null))
        // as the startup tracker does when the first activity is created
        startupClassifier.evaluateStartup(sdkInitEndMs = clock.now(), appInitEndMs = null, postAppInitTimeMs = clock.now())
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertEquals(0, currentSessionPartSpan.discardCount)
        assertNotNull(currentSessionPartSpan.sessionPartSpan)

        eventBus.emit(ActivityLifecycle.DESTROYED, routing)
        assertEquals(1, currentSessionPartSpan.discardCount)
        assertNull(currentSessionPartSpan.sessionPartSpan)

        val launch = Activity()
        eventBus.emit(ActivityLifecycle.PRE_CREATED, launch)
        assertNotNull(currentSessionPartSpan.sessionPartSpan)
        eventBus.emit(ActivityLifecycle.STARTED, launch)
        eventBus.emit(ActivityLifecycle.DESTROYED, launch)
        assertEquals(1, currentSessionPartSpan.discardCount)
        assertNotNull(currentSessionPartSpan.sessionPartSpan)
    }

    @Test
    fun `a window task that started before the foreground leaves the foreground part alone`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            timersIgnoreCancel = true,
        )
        orchestrator.onForeground()
        val foregroundSpan = currentSessionPartSpan.sessionPartSpan
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertEquals(0, currentSessionPartSpan.discardCount)
        assertSame(foregroundSpan, currentSessionPartSpan.sessionPartSpan)

        // the foreground stops activity tracking even when no activity start was seen
        orchestrator.onBackground()
        val backgroundSpan = currentSessionPartSpan.sessionPartSpan
        eventBus.emit(ActivityLifecycle.PRE_CREATED, Activity())
        assertSame(backgroundSpan, currentSessionPartSpan.sessionPartSpan)
    }

    @Test
    fun `a process started in the foreground ignores activity events`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundDisabledConfigService(),
        )
        val sessionPartSpan = currentSessionPartSpan.sessionPartSpan
        val routing = Activity()
        eventBus.emit(ActivityLifecycle.PRE_CREATED, routing)
        eventBus.emit(ActivityLifecycle.DESTROYED, routing)
        assertSame(sessionPartSpan, currentSessionPartSpan.sessionPartSpan)
        assertEquals(0, currentSessionPartSpan.discardCount)
    }

    @Test
    fun `foregrounding within background-startup window does not resolve the startup classification`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
        )
        val initialUserSession = activeUserSession()

        clock.tick(1000)
        orchestrator.onForeground()

        with(checkNotNull(activeUserSession())) {
            assertEquals(initialUserSession.userSessionId, userSessionId)
            assertEquals(false, isBackgroundOnly)
            assertNull(startupClassifier.startupType())
        }

        // the previously scheduled timer should be cancelled and not classify the startup type
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS)
        assertNull(startupClassifier.startupType())
    }

    @Test
    fun `unclassified user session is persisted as background-only during the window`() {
        val store = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        val initialUserSession = activeUserSession()
        assertNull(initialUserSession.isBackgroundOnly)
        // a new user session is written soon
        assertEquals(1, store.writeSoonCount)

        // persisted user session will presume it's background-only because it will only be read in this state if the process dies with
        // it being further classified
        val persisted = checkNotNull(store.state.userSession)
        assertEquals(initialUserSession.userSessionId, persisted.userSessionId)
        assertEquals(true, persisted.isBackgroundOnly)

        // foregrounding within the window rewrites the persisted copy as a regular session, written soon
        clock.tick(1000)
        orchestrator.onForeground()
        assertEquals(false, checkNotNull(store.state.userSession).isBackgroundOnly)
        assertEquals(2, store.writeSoonCount)

        // each later part of the classified session writes its index soon
        clock.tick(1000)
        orchestrator.onBackground()
        clock.tick(1000)
        orchestrator.onForeground()
        assertEquals(4, store.writeSoonCount)
        assertEquals(0, store.updatesSinceWriteSoon)
    }

    @Test
    fun `the foreground classification is written with the new part index ahead of the part's own files`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        val backing = FakePersistedSdkStateStore()
        var written: PersistedSdkState? = null
        var partDirsAtWrite = -1
        val recordingStore = object : PersistedSdkStateStore by backing {
            override fun writeSoon() {
                written = backing.state
                // running everything queued so far shows whether any of the new part's files were queued ahead of this write
                sessionPersistenceExecutor.runCurrentlyBlocked()
                partDirsAtWrite = partDirs().size
                backing.writeSoon()
            }
        }
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = multiFilePersistenceConfigService(),
            stateStoreOverride = recordingStore,
        )

        clock.tick(1000)
        orchestrator.onForeground()

        with(checkNotNull(checkNotNull(written).userSession)) {
            assertEquals(false, isBackgroundOnly)
            assertEquals(activeUserSession().partIndex, partIndex)
        }
        sessionPersistenceExecutor.runCurrentlyBlocked()
        assertEquals(partDirsAtWrite + 1, partDirs().size)
    }

    @Test
    fun `the foreground classification is written soon when the transition throws before writing it`() {
        val backing = FakePersistedSdkStateStore()
        var failPartIndexUpdate = false
        val flakyStore = object : PersistedSdkStateStore by backing {
            override fun update(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState {
                val partIndex = backing.state.userSession?.partIndex
                return backing.update(action).also {
                    check(!failPartIndexUpdate || it.userSession?.partIndex == partIndex) { "simulated write failure" }
                }
            }
        }
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = flakyStore,
        )

        failPartIndexUpdate = true
        clock.tick(1000)
        assertThrows(IllegalStateException::class.java) { orchestrator.onForeground() }
        assertEquals(false, checkNotNull(backing.state.userSession).isBackgroundOnly)
        // one for the user session the SDK started with, one from the transition that threw
        assertEquals(2, backing.writeSoonCount)
    }

    @Test
    fun `manual end during the background-startup window terminates the pending session`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
        )
        val pending = activeUserSession()

        clock.tick(1000)
        orchestrator.endSessionWithManual()

        // the replacement is created in the background, so it is committed background-only
        val replacement = activeUserSession()
        assertNotEquals(pending.userSessionId, replacement.userSessionId)
        assertEquals(true, replacement.isBackgroundOnly)

        // the previously scheduled timer should be cancelled and not classify the startup type
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertNull(startupClassifier.startupType())
    }

    @Test
    fun `crash during the background-startup window leaves the pending session untouched`() {
        val store = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )
        val initialUserSession = activeUserSession()

        orchestrator.handleCrash("crash-id")

        assertEquals(initialUserSession.userSessionId, activeUserSession().userSessionId)
        assertEquals(true, checkNotNull(store.state.userSession).isBackgroundOnly)
    }

    @Test
    fun `restored regular user session continues in background past the startup window until its inactivity deadline`() {
        val store = storeWithUserSession(userSessionId = "regular-id")
        val inactivityDeadlineMs = clock.now() + inactivityMs

        clock.tick(1500)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )

        with(checkNotNull(activeUserSession())) {
            assertEquals("regular-id", userSessionId)
            assertEquals(false, isBackgroundOnly)
            assertNull(startupClassifier.startupType())
        }

        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)

        with(checkNotNull(activeUserSession())) {
            assertEquals("regular-id", userSessionId)
            assertEquals(false, isBackgroundOnly)
            assertNull(startupClassifier.startupType())
        }

        runTimerThread(inactivityDeadlineMs - clock.now() - 1)
        assertEquals("regular-id", activeUserSession().userSessionId)

        runTimerThread(1)
        with(activeUserSession()) {
            assertNotEquals("regular-id", userSessionId)
            assertEquals(true, isBackgroundOnly)
        }
        assertEquals("1", destination.attributes[EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART])
        assertEquals(
            EmbUserSessionTerminationReasonValues.INACTIVITY,
            destination.attributes[EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON],
        )
        assertNoSdkErrors()
    }

    @Test
    fun `restored regular user session ends at its inactivity deadline in background with capture disabled`() {
        val store = storeWithUserSession(userSessionId = "regular-id")

        clock.tick(1500)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = store,
        )
        assertEquals("regular-id", activeUserSession().userSessionId)

        runTimerThread(inactivityMs - 1500)
        assertNull(orchestrator.currentUserSession())
        assertNull(store.snapshot().userSession)
        assertNoSdkErrors()
    }

    @Test
    fun `restored regular user session foregrounded before its inactivity deadline is not ended by the timer`() {
        val store = storeWithUserSession(userSessionId = "regular-id")

        clock.tick(1500)
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
            stateStoreOverride = store,
        )
        orchestrator.onForeground()

        runTimerThread(inactivityMs)
        assertEquals("regular-id", activeUserSession().userSessionId)
    }

    @Test
    fun `with background capture off no user session exists until a foreground inside the window starts the first part`() {
        val store = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = store,
        )
        val events = recordUserSessionEvents()

        assertNull(sessionTracker.getActiveSessionPart())
        assertEquals(0, payloadCollator.baCount.get())
        assertNull(orchestrator.currentUserSession())
        assertNull(store.state.userSession)
        assertEquals(0, store.writeSoonCount)
        assertEquals(emptyList<Pair<String, String>>(), events.describe())
        assertTrue(currentSessionPartSpan.spanLinksPaused)

        clock.tick(1000)
        orchestrator.onForeground()
        userSessionEventExecutor.runCurrentlyBlocked()
        assertFalse(currentSessionPartSpan.spanLinksPaused)

        val userSession = activeUserSession()
        with(userSession) {
            assertEquals(false, isBackgroundOnly)
            assertEquals(1L, userSessionNumber)
            assertEquals(1, partIndex)
            assertEquals(clock.now(), startTimeMs)
        }
        with(checkNotNull(sessionTracker.getActiveSessionPart())) {
            assertEquals(1, sessionPartNumber)
            assertEquals(1, userSessionPartIndex)
            assertEquals(clock.now(), startTime)
        }
        assertEquals(false, checkNotNull(store.state.userSession).isBackgroundOnly)
        assertEquals(1, store.writeSoonCount)
        assertEquals(listOf("active" to userSession.userSessionId), events.describe())

        // with background capture on, the background part starts at once, so links are never paused
        startupClassifier = StartupClassifierImpl()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
        )
        assertEquals(0, currentSessionPartSpan.pauseSpanLinksCount)
    }

    @Test
    fun `with background capture off a first part whose transition throws after it started still resumes span links`() {
        val backing = FakePersistedSdkStateStore()
        var failPartIndexUpdate = false
        val flakyStore = object : PersistedSdkStateStore by backing {
            override fun update(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState {
                val partIndex = backing.state.userSession?.partIndex
                return backing.update(action).also {
                    // the first part's index, written after the part has started, fails; the new user session's write doesn't
                    check(!failPartIndexUpdate || partIndex == null || it.userSession?.partIndex == partIndex) { "simulated write failure" }
                }
            }
        }
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = flakyStore,
        )
        assertTrue(currentSessionPartSpan.spanLinksPaused)

        failPartIndexUpdate = true
        clock.tick(1000)
        assertThrows(IllegalStateException::class.java) { orchestrator.onForeground() }
        assertNotNull(sessionTracker.getActiveSessionPart())
        assertFalse(currentSessionPartSpan.spanLinksPaused)
    }

    @Test
    fun `with background capture off a foreground after the window starts the first user session`() {
        val store = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = store,
        )
        val events = recordUserSessionEvents()

        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertNull(orchestrator.currentUserSession())
        assertNull(store.state.userSession)
        assertEquals(0, store.writeSoonCount)

        clock.tick(1000)
        orchestrator.onForeground()
        userSessionEventExecutor.runCurrentlyBlocked()

        val regular = activeUserSession()
        assertEquals(1L, regular.userSessionNumber)
        assertEquals(1, regular.partIndex)
        assertEquals(false, regular.isBackgroundOnly)
        assertEquals(clock.now(), regular.startTimeMs)
        with(checkNotNull(sessionTracker.getActiveSessionPart())) {
            assertEquals(1, sessionPartNumber)
            assertEquals(1, userSessionPartIndex)
        }
        assertEquals(false, checkNotNull(store.state.userSession).isBackgroundOnly)
        // no user session ended, so what was scoped before the first part carries into it
        assertEquals(0, (userSessionPropertiesService as FakeUserSessionPropertiesService).cleanupAfterUserSessionEndCallCount)
        assertEquals(listOf("active" to regular.userSessionId), events.describe())
    }

    @Test
    fun `with background capture off a restored background-only user session is reused in the background and replaced at the foreground`() {
        val ordinalStore = FakeOrdinalStore().apply { repeat(2) { incrementAndGet(Ordinal.UserSession) } }
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            ordinalStoreOverride = ordinalStore,
            stateStoreOverride = storeWithUserSession("bg-session-id", isBackgroundOnly = true),
        )
        val events = recordUserSessionEvents()
        assertEquals(listOf("active" to "bg-session-id"), events.describe())

        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        with(activeUserSession()) {
            assertEquals("bg-session-id", userSessionId)
            assertEquals(true, isBackgroundOnly)
        }

        clock.tick(1000)
        orchestrator.onForeground()
        with(activeUserSession()) {
            assertNotEquals("bg-session-id", userSessionId)
            assertEquals(3L, userSessionNumber)
            assertEquals(false, isBackgroundOnly)
        }
        assertEquals(3, checkNotNull(sessionTracker.getActiveSessionPart()).sessionPartNumber)

        startupClassifier = StartupClassifierImpl()
        clock.tick(1000)
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = storeWithUserSession("bg-session-id-2", isBackgroundOnly = true),
        )
        with(activeUserSession()) {
            assertNotEquals("bg-session-id-2", userSessionId)
            assertEquals(false, isBackgroundOnly)
        }
    }

    @Test
    fun `with background capture off a crash or manual end inside the window leaves no user session`() {
        val crashStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = crashStore,
        )
        orchestrator.handleCrash("crash-id")
        assertNull(orchestrator.currentUserSession())
        assertNull(crashStore.state.userSession)

        startupClassifier = StartupClassifierImpl()
        val ordinalStore = FakeOrdinalStore()
        val endStore = FakePersistedSdkStateStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            ordinalStoreOverride = ordinalStore,
            stateStoreOverride = endStore,
        )
        val events = recordUserSessionEvents()
        clock.tick(1000)
        orchestrator.endSessionWithManual()
        userSessionEventExecutor.runCurrentlyBlocked()
        assertNull(orchestrator.currentUserSession())
        assertNull(endStore.state.userSession)
        assertEquals(emptyList<Pair<String, String>>(), events.describe())

        clock.tick(1000)
        orchestrator.onForeground()
        assertEquals(1L, activeUserSession().userSessionNumber)
        assertEquals(1, checkNotNull(sessionTracker.getActiveSessionPart()).sessionPartNumber)

        // a restored user session ended manually inside the window leaves the startup unclassified
        startupClassifier = StartupClassifierImpl()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            stateStoreOverride = storeWithUserSession("restored-id"),
        )
        val restoredEvents = recordUserSessionEvents()
        clock.tick(1000)
        orchestrator.endSessionWithManual()
        userSessionEventExecutor.runCurrentlyBlocked()
        assertNull(orchestrator.currentUserSession())
        assertEquals(listOf("active" to "restored-id", "ended" to "restored-id"), restoredEvents.describe())
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertNull(startupClassifier.startupType())
        assertEquals(1, currentSessionPartSpan.discardCount)
    }

    @Test
    fun `with background capture off the background-startup window ends at its bound`() {
        val ordinalStore = FakeOrdinalStore()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            ordinalStoreOverride = ordinalStore,
        )
        clock.tick(BACKGROUND_STARTUP_WINDOW_MS - 1)
        orchestrator.onForeground()
        assertEquals(1L, activeUserSession().userSessionNumber)
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertNull(startupClassifier.startupType())

        startupClassifier = StartupClassifierImpl()
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundDisabledConfigService(),
            ordinalStoreOverride = ordinalStore,
            stateStoreOverride = FakePersistedSdkStateStore(),
        )
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS)
        assertEquals(StartupType.Background, startupClassifier.startupType())
        assertNull(orchestrator.currentUserSession())
        orchestrator.onForeground()
        assertEquals(2L, activeUserSession().userSessionNumber)
    }

    @Test
    fun `cold start foregrounding within the background-startup window is classified regular`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
        )
        val initialUserSession = activeUserSession()

        // A slow Application.onCreate keeps the app in the background for most of the window before the first activity foregrounds.
        // As long as that happens within the background-startup window, the session created at process start should still
        // become regular user session.
        clock.tick(BACKGROUND_STARTUP_WINDOW_MS - 1)
        orchestrator.onForeground()

        with(checkNotNull(activeUserSession())) {
            assertEquals(initialUserSession.userSessionId, userSessionId)
            assertEquals(false, isBackgroundOnly)
        }

        // the previously scheduled timer should be cancelled
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        with(checkNotNull(activeUserSession())) {
            assertEquals(initialUserSession.userSessionId, userSessionId)
            assertEquals(false, isBackgroundOnly)
            assertNull(startupClassifier.startupType())
        }
    }

    @Test
    fun `background startup timer doesn't reclassify startup if already classified`() {
        createOrchestrator(
            startingProcessState = ProcessState.Background,
            configService = backgroundEnabledConfigService(),
        )
        val initialUserSession = activeUserSession()

        startupClassifier.evaluateStartup(
            sdkInitEndMs = clock.now(),
            appInitEndMs = clock.now() + 1,
            postAppInitTimeMs = clock.now() + 2,
        )
        assertEquals(StartupType.Cold, startupClassifier.startupType())

        // The timer fires but doesn't reclassify the startup or classify the user session
        runTimerThread(BACKGROUND_STARTUP_WINDOW_MS + 1)
        assertNull(activeUserSession().isBackgroundOnly)
        assertNull(destination.attributes[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])

        // the imminent foregrounding that occurs after startup classification will classify the session
        orchestrator.onForeground()
        with(checkNotNull(activeUserSession())) {
            assertEquals(initialUserSession.userSessionId, userSessionId)
            assertEquals(false, isBackgroundOnly)
        }
    }

    @Test
    fun `slow listener on a user session end does not block onForeground`() {
        createOrchestrator(
            startingProcessState = ProcessState.Foreground,
            configService = backgroundEnabledConfigService(),
        )
        orchestrator.onBackground()

        val inListener = CountDownLatch(1)
        val releaseListener = CountDownLatch(1)
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        orchestrator.addUserSessionListener { event ->
            events.add(event)
            if (event is UserSessionEvent.UserSessionEnded && inListener.count > 0) {
                inListener.countDown()
                releaseListener.await(10, TimeUnit.SECONDS)
            }
        }
        userSessionEventExecutor.runCurrentlyBlocked()
        events.clear()

        runTimerThread(inactivityMs)
        val deliveryThread = thread { userSessionEventExecutor.runCurrentlyBlocked() }
        inListener.assertCountedDown(5_000)

        orchestrator.onForeground()
        val listenerStillBlocked = releaseListener.count == 1L
        releaseListener.countDown()
        deliveryThread.join(10_000)
        assertFalse(deliveryThread.isAlive)
        userSessionEventExecutor.runCurrentlyBlocked()

        assertTrue("onForeground waited for the listener", listenerStillBlocked)
        assertEquals(
            listOf(
                UserSessionEvent.UserSessionEnded::class,
                UserSessionEvent.UserSessionActive::class,
                UserSessionEvent.UserSessionEnded::class,
                UserSessionEvent.UserSessionActive::class,
            ),
            events.map { it::class },
        )
        assertEquals(events[1].userSessionId, events[2].userSessionId)
        assertEquals(activeUserSession().userSessionId, events[3].userSessionId)
    }

    private fun backgroundEnabledConfigService() = FakeConfigService(
        config = backgroundActivityConfig(true),
        sessionBehavior = FakeUserSessionBehavior(
            maxSessionDurationMs = maxDurationMs,
            sessionInactivityTimeoutMs = inactivityMs,
        ),
    )

    private fun backgroundDisabledConfigService() = FakeConfigService(
        config = backgroundActivityConfig(false),
        sessionBehavior = FakeUserSessionBehavior(
            maxSessionDurationMs = maxDurationMs,
            sessionInactivityTimeoutMs = inactivityMs,
        ),
    )

    private fun sessionLimitsConfigService(
        customMaxSessionDurationMs: Long = maxDurationMs,
        customInactivityTimeoutMs: Long = inactivityMs,
    ) = FakeConfigService(
        config = persistenceConfig(),
        sessionBehavior = FakeUserSessionBehavior(
            maxSessionDurationMs = customMaxSessionDurationMs,
            sessionInactivityTimeoutMs = customInactivityTimeoutMs,
        ),
    )

    private fun persistenceConfig() = EmbraceConfig(persistence = persistenceMode::config)

    private fun backgroundActivityConfig(enabled: Boolean) = EmbraceConfig(
        backgroundActivity = { BackgroundActivityConfig(captureEnabled = { enabled }) },
        persistence = persistenceMode::config,
    )

    private fun storeWithUserSession(
        userSessionId: String,
        startTimeMs: Long = clock.now(),
        lastActivityMs: Long = startTimeMs,
        userSessionNumber: Long = 2L,
        partIndex: Int = 1,
        isBackgroundOnly: Boolean = false,
        persistedMaxDurationMs: Long = maxDurationMs,
        persistedInactivityTimeoutMs: Long = inactivityMs,
    ): FakePersistedSdkStateStore = FakePersistedSdkStateStore().apply {
        update {
            userSession = UserSessionMetadata.Classified(
                startTimeMs = startTimeMs,
                userSessionId = userSessionId,
                userSessionNumber = userSessionNumber,
                maxDurationSecs = TimeUnit.MILLISECONDS.toSeconds(persistedMaxDurationMs),
                inactivityTimeoutSecs = TimeUnit.MILLISECONDS.toSeconds(persistedInactivityTimeoutMs),
                partIndex = partIndex,
                lastActivityMs = lastActivityMs,
                isBackgroundOnly = isBackgroundOnly,
            )
        }
    }

    private fun multiFilePersistenceConfigService(backgroundActivity: Boolean = true) = FakeConfigService(
        config = EmbraceConfig(
            backgroundActivity = { BackgroundActivityConfig(captureEnabled = { backgroundActivity }) },
            persistence = { PersistenceConfig(multiFileEnabled = { true }) },
        ),
    )

    /**
     * Drains the session persistence worker and returns the session part directories on disk, in
     * the order they will be delivered.
     */
    private fun sessionPartDirs(): List<SessionPartDirectory> {
        drainPersistence()
        return partDirs()
    }

    private fun persistedPartCount(): Int = when (persistenceMode) {
        PersistenceMode.SingleFile -> store.storedSessionPartPayloads.size
        PersistenceMode.MultiFile -> {
            if (!sessionPersistenceExecutor.isShutdown) {
                drainPersistence()
            }
            partDirs().count { sessionSpanOnDisk(it.sessionPartId)?.end_time_unix_nano != null }
        }
    }

    private fun partDirs(): List<SessionPartDirectory> =
        (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .sortedWith(SessionPartDirectory.comparator)

    /**
     * Drains the session persistence worker and returns the session span persisted for the given
     * session part, if any.
     */
    private fun sessionSpanIn(sessionPartId: String): SpanProto? {
        drainPersistence()
        return sessionSpanOnDisk(sessionPartId)
    }

    private fun drainPersistence() = sessionPersistenceExecutor.drainWrites()

    /**
     * The session span persisted for the given session part: logged as a completed span once its
     * part has ended, and held in the span snapshots until then.
     */
    private fun sessionSpanOnDisk(sessionPartId: String): SpanProto? {
        val directory = partDirs().single { it.sessionPartId == sessionPartId }
        val partDir = File(sessionsDir, directory.dirName)
        return completedSpansOnDisk(partDir).lastOrNull(::isSessionSpan)
            ?: spanSnapshotsOnDisk(partDir).lastOrNull(::isSessionSpan)
    }

    private fun completedSpansOnDisk(partDir: File): List<SpanProto> {
        val bytes = File(partDir, "completed_spans.pb").takeIf(File::isFile)?.readBytes() ?: return emptyList()
        return SpanCollection.ADAPTER.decode(bytes).spans
    }

    private fun spanSnapshotsOnDisk(partDir: File): List<SpanProto> =
        File(partDir, "span_snapshots.pb")
            .takeIf(File::isFile)
            ?.inputStream()
            ?.use(SpanCollection.ADAPTER::decode)
            ?.spans
            .orEmpty()

    private fun isSessionSpan(span: SpanProto): Boolean =
        span.attributes.any { it.key == "emb.type" && it.value_ == "ux.session" }

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    private fun recordUserSessionEvents(): List<UserSessionEvent> {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        orchestrator.addUserSessionListener { events.add(it) }
        userSessionEventExecutor.runCurrentlyBlocked()
        return events
    }

    private fun List<UserSessionEvent>.describe(): List<Pair<String, String>> = map {
        when (it) {
            is UserSessionEvent.UserSessionActive -> "active" to it.userSessionId
            is UserSessionEvent.UserSessionEnded -> "ended" to it.userSessionId
        }
    }

    private fun activeUserSession(): UserSessionMetadata = checkNotNull(orchestrator.currentUserSession())

    private fun runTimerThread(timeIncrementBeforeUnblockMs: Long = 0L) {
        if (timeIncrementBeforeUnblockMs > 0L) {
            clock.tick(timeIncrementBeforeUnblockMs)
        }
        inactivityWorkerExecutor.runCurrentlyBlocked()
    }

    private fun validateSession(
        sessionPartSpan: EmbraceSdkSpan?,
        endTimeMs: Long,
        endType: LifeEventType,
    ) {
        assertEquals(
            endType.value,
            destination.attributes[EmbSessionAttributes.EMB_SESSION_END_TYPE],
        )
        assertEquals(endTimeMs, checkNotNull(sessionPartSpan).snapshot()?.endTimeNanos?.nanosToMillis())
    }
}

/**
 * Runs a scheduled task even after it is cancelled, as happens to a task that had already started when it was cancelled.
 */
private class CancelIgnoringExecutor(
    private val delegate: BlockingScheduledExecutorService,
) : ScheduledExecutorService by delegate {
    override fun schedule(command: Runnable?, delay: Long, unit: TimeUnit?): ScheduledFuture<*> {
        val future = delegate.schedule(command, delay, unit)
        return object : ScheduledFuture<Unit> by future {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        }
    }
}
