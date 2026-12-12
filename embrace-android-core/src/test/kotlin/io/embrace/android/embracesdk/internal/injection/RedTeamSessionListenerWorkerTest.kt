package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEnvelopeMetadataSource
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeLogLimitingService
import io.embrace.android.embracesdk.fakes.FakeMetadataService
import io.embrace.android.embracesdk.fakes.FakeOrdinalStore
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSessionPartEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeSessionPartTracker
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeUserService
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.FakeWorkerThreadPool
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Red-team reproduction of F36: the orchestrator is given the NonIoRegWorker for its own timers and for delivering user session
 * events, so a listener that blocks holds up every other task on that worker.
 */
internal class RedTeamSessionListenerWorkerTest {

    private val initServices = TestInitServices(otelSdkMode = OtelSdkMode.COMPAT)
    private val workerThreadPool = FakeWorkerThreadPool(fakeInitServices = initServices)

    @Test
    fun `F36 a user session listener that blocks does not hold up other tasks on the SDK's background worker`() {
        val worker = workerThreadPool.backgroundWorker(Worker.Background.NonIoRegWorker)
        val orchestrator = createSessionOrchestrator(
            clock = initServices.clock,
            errorHandler = initServices.errorHandler,
            uuidSource = initServices.uuidSource,
            startupClassifier = initServices.startupClassifier,
            telemetryService = initServices.telemetryService,
            configService = FakeConfigService(),
            processStateTracker = FakeProcessStateTracker(),
            sessionPartTracker = FakeSessionPartTracker(),
            sessionIdsProvider = FakeSessionIdsProvider(),
            userService = FakeUserService(),
            userSessionPropertiesService = FakeUserSessionPropertiesService(),
            telemetryDestination = FakeTelemetryDestination(),
            experimentRecordsProvider = { null },
            currentSessionPartSpan = FakeCurrentSessionPartSpan(),
            spanRepository = SpanRepository(FakeErrorHandler()),
            processIdentifier = "pid",
            sessionPartEnvelopeSource = FakeSessionPartEnvelopeSource(),
            logEnvelopeSource = FakeLogEnvelopeSource(),
            metadataService = FakeMetadataService(),
            resourceSource = FakeEnvelopeResourceSource(),
            envelopeMetadataSource = FakeEnvelopeMetadataSource(),
            payloadStore = null,
            payloadCachingService = null,
            instrumentationRegistry = InstrumentationRegistryImpl(initServices.errorHandler),
            startupDurationProvider = { null },
            appVersionStartupCounterProvider = { null },
            logLimitingService = FakeLogLimitingService(),
            ordinalStore = FakeOrdinalStore(),
            stateStore = FakePersistedSdkStateStore(),
            backgroundWorker = worker,
            sessionPersistenceWorker = workerThreadPool.backgroundWorker(Worker.Background.PersistenceWorker),
            sessionReadWorker = workerThreadPool.backgroundWorker(Worker.Background.IoRegWorker),
            sessionPartReader = null,
        )

        val listenerRunning = CountDownLatch(1)
        val releaseListener = CountDownLatch(1)
        orchestrator.addUserSessionListener {
            listenerRunning.countDown()
            releaseListener.await(LISTENER_BLOCK_SECONDS, TimeUnit.SECONDS)
        }
        orchestrator.start()
        orchestrator.startDeliveringUserSessionEvents()
        try {
            assertTrue("the listener was never called", listenerRunning.await(5, TimeUnit.SECONDS))

            val otherTaskRan = CountDownLatch(1)
            worker.submit { otherTaskRan.countDown() }
            assertTrue(
                "a task on the SDK's NonIoRegWorker waited for the app's blocked listener",
                otherTaskRan.await(1, TimeUnit.SECONDS),
            )
        } finally {
            releaseListener.countDown()
            orchestrator.close()
        }
    }

    private companion object {
        const val LISTENER_BLOCK_SECONDS = 10L
    }
}
