// Target path: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/injection/C5_UserSessionEventWorkerContentionRedTeamTest.kt
// Run command: ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.injection.C5_UserSessionEventWorkerContentionRedTeamTest"
@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.injection

import android.app.ActivityManager
import android.app.Application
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
import io.embrace.android.embracesdk.fakes.FakePayloadStore
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.fakes.FakeSessionPartEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeUserService
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.fakes.FakeVersionChecker
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.arch.startup.StartupClassifierImpl
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.id.SessionPartTrackerImpl
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Finding 3 (fails at c9e594e9d):
// createSessionOrchestrator passes the single-threaded NonIoRegWorker for both backgroundWorker and
// userSessionEventWorker, so a slow/blocking app UserSessionEventListener stalls unrelated NonIoRegWorker work
// (session timers, log batch flushing, span timeout sweeps, connectivity updates).
internal class C5_UserSessionEventWorkerContentionRedTeamTest {

    @Test
    fun `slow user session listener does not block unrelated NonIoRegWorker tasks`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val workerPool = WorkerThreadPoolImpl(errorHandler)
        val nonIoWorker = workerPool.backgroundWorker(Worker.Background.NonIoRegWorker)
        val clock = FakeClock()
        val currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { initializeService(clock.now()) }
        val sessionTracker = SessionPartTrackerImpl(
            activityManager = lazyOf<ActivityManager?>(null),
            errorHandler = errorHandler,
            versionChecker = FakeVersionChecker(true),
        )
        val orchestrator = createSessionOrchestrator(
            clock = clock,
            errorHandler = errorHandler,
            uuidSource = TestUuidSource(),
            startupClassifier = StartupClassifierImpl(),
            telemetryService = FakeInternalTelemetryService(),
            configService = FakeConfigService(),
            processStateTracker = FakeProcessStateTracker(ProcessState.Foreground),
            sessionPartTracker = sessionTracker,
            sessionIdsProvider = object : SessionIdsProvider {
                override fun getCurrentSessionPartId(): String = sessionTracker.getActiveSessionPartId() ?: ""
                override fun getCurrentUserSessionId(): String = ""
                override fun getActiveSessionIds(): SessionIdsSnapshot =
                    SessionIdsSnapshot("", sessionTracker.getActiveSessionPartId() ?: "")
            },
            userService = FakeUserService(),
            userSessionPropertiesService = FakeUserSessionPropertiesService(),
            telemetryDestination = FakeTelemetryDestination(),
            experimentRecordsProvider = { null },
            currentSessionPartSpan = currentSessionPartSpan,
            spanRepository = SpanRepository(errorHandler),
            processIdentifier = "proc-1",
            sessionPartEnvelopeSource = FakeSessionPartEnvelopeSource(),
            logEnvelopeSource = FakeLogEnvelopeSource(),
            metadataService = FakeMetadataService(),
            resourceSource = FakeEnvelopeResourceSource(),
            envelopeMetadataSource = FakeEnvelopeMetadataSource(),
            payloadStore = FakePayloadStore(),
            payloadCachingService = null,
            instrumentationRegistry = InstrumentationRegistryImpl(errorHandler).apply {
                add { FakeDataSource(Application()) }
            },
            startupDurationProvider = { 0L },
            appVersionStartupCounterProvider = { 1 },
            logLimitingService = FakeLogLimitingService(),
            ordinalStore = FakeOrdinalStore(),
            stateStore = FakePersistedSdkStateStore(),
            backgroundWorker = nonIoWorker,
            sessionPersistenceWorker = workerPool.backgroundWorker(Worker.Background.PersistenceWorker),
            sessionReadWorker = workerPool.backgroundWorker(Worker.Background.IoRegWorker),
            sessionPartReader = null,
        )

        val listenerEntered = CountDownLatch(1)
        val releaseListener = CountDownLatch(1)
        val unrelatedTaskRan = CountDownLatch(1)

        try {
            orchestrator.addUserSessionListener {
                listenerEntered.countDown()
                releaseListener.await(5, TimeUnit.SECONDS)
            }
            orchestrator.start()
            orchestrator.startDeliveringUserSessionEvents()

            assertTrue("Listener should start executing", listenerEntered.await(2, TimeUnit.SECONDS))

            // Simulate any SDK timer/connectivity/log-flush task scheduled on NonIoRegWorker while listener runs.
            nonIoWorker.submit { unrelatedTaskRan.countDown() }

            // Fails at c9e594e9d because userSessionEventWorker shares the single-threaded NonIoRegWorker.
            assertTrue(
                "Unrelated NonIoRegWorker task should not be blocked by a slow UserSessionEventListener",
                unrelatedTaskRan.await(500, TimeUnit.MILLISECONDS),
            )
        } finally {
            releaseListener.countDown()
            orchestrator.close()
            workerPool.close()
        }
    }
}
