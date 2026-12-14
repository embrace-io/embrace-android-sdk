// Target path: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/C4_SessionOrchestratorForegroundRestoreRedTeamTest.kt
// Run command: ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.session.orchestrator.C4_SessionOrchestratorForegroundRestoreRedTeamTest"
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
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.fakes.FakeVersionChecker
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.arch.startup.StartupClassifierImpl
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.resolved.BackgroundActivityConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.id.SessionPartTrackerImpl
import io.embrace.android.embracesdk.internal.session.message.PayloadFactoryImpl
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.session.UserSessionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

// Finding 2 (fails at c9e594e9d):
// When ActivityProcessLifecycleTracker starts in Foreground during Application.onCreate() after a previous
// background-only launch died, SessionOrchestratorImpl marks userSessionRestoreDecision as Restored and
// enqueues UserSessionActive(bg-id), then immediately terminates bg-id in createInitialSessionPart() without
// creating any session part for bg-id or updating userSessionRestoreDecision.
internal class C4_SessionOrchestratorForegroundRestoreRedTeamTest {

    @Test
    fun `cold foreground launch after dead background-only session terminates restore decision and delivers only active foreground session`() {
        val clock = FakeClock()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val configService = FakeConfigService(
            config = EmbraceConfig(backgroundActivity = { BackgroundActivityConfig(captureEnabled = { true }) }),
        )
        val stateStore = FakePersistedSdkStateStore().apply {
            update {
                userSession = UserSessionMetadata.Classified(
                    startTimeMs = clock.now(),
                    userSessionId = "dead-bg-session",
                    userSessionNumber = 1L,
                    maxDurationSecs = TimeUnit.MINUTES.toSeconds(10),
                    inactivityTimeoutSecs = TimeUnit.MINUTES.toSeconds(5),
                    partIndex = 1,
                    lastActivityMs = clock.now(),
                    isBackgroundOnly = true,
                )
            }
        }
        val eventExecutor = BlockingScheduledExecutorService(clock, true)
        val currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { initializeService(clock.now()) }
        val destination = FakeTelemetryDestination()
        val sessionTracker = SessionPartTrackerImpl(
            activityManager = lazyOf<ActivityManager?>(null),
            errorHandler = errorHandler,
            versionChecker = FakeVersionChecker(true),
        )
        val instrumentationRegistry = InstrumentationRegistryImpl(errorHandler).apply {
            add { FakeDataSource(Application()) }
        }
        val orchestrator = SessionOrchestratorImpl(
            processStateTracker = FakeProcessStateTracker(ProcessState.Foreground),
            payloadFactory = PayloadFactoryImpl(
                payloadMessageCollator = FakePayloadMessageCollator(currentSessionPartSpan = currentSessionPartSpan),
                logEnvelopeSource = FakeLogEnvelopeSource(),
                configService = configService,
                errorHandler = errorHandler,
            ),
            clock = clock,
            configService = configService,
            sessionTracker = sessionTracker,
            boundaryDelegate = OrchestratorBoundaryDelegate(FakeUserSessionPropertiesService()),
            payloadStore = FakePayloadStore(),
            payloadCachingService = null,
            instrumentationRegistry = instrumentationRegistry,
            destination = destination,
            sessionPartSpanAttrPopulator = SessionPartSpanAttrPopulatorImpl(
                destination = destination,
                startupDurationProvider = { 0 },
                appVersionStartupCounterProvider = { null },
                logLimitingService = FakeLogLimitingService(),
                metadataService = FakeMetadataService(),
                processIdentifier = "process-id",
                experimentRecordsProvider = { null },
            ),
            ordinalStore = FakeOrdinalStore(),
            stateStore = stateStore,
            errorHandler = errorHandler,
            backgroundWorker = fakeBackgroundWorker(),
            userSessionEventWorker = BackgroundWorker(eventExecutor),
            uuidSource = TestUuidSource(),
            startupClassifier = StartupClassifierImpl(),
            sessionPartWriter = null,
        )

        val deliveredEvents = mutableListOf<UserSessionEvent>()
        val currentIdDuringFirstCallback = mutableListOf<String?>()

        orchestrator.attach()
        orchestrator.addUserSessionListener { event ->
            if (deliveredEvents.isEmpty()) {
                currentIdDuringFirstCallback += orchestrator.currentUserSession()?.userSessionId
            }
            deliveredEvents += event
        }
        orchestrator.start()
        orchestrator.startDeliveringUserSessionEvents()
        eventExecutor.runCurrentlyBlocked()

        val activeId = checkNotNull(orchestrator.currentUserSession()?.userSessionId)
        assertNotEquals("dead-bg-session", activeId)

        // Resurrection needs Terminated so the dead process's final background-only part gets stamped.
        assertEquals(
            UserSessionRestoreDecision.Terminated(
                userSessionId = "dead-bg-session",
                backgroundOnly = true,
                reason = EmbUserSessionTerminationReasonValues.BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED,
            ),
            orchestrator.userSessionRestoreDecision,
        )

        // Listeners added at start should only receive UserSessionActive for the active foreground session,
        // matching currentUserSessionId during their first callback.
        assertEquals(listOf(UserSessionEvent.UserSessionActive.create(activeId)), deliveredEvents)
        assertEquals(listOf(activeId), currentIdDuringFirstCallback)
    }
}
