package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeDeliveredAeiStore
import io.embrace.android.embracesdk.fakes.FakeNavigationTrackingService
import io.embrace.android.embracesdk.fakes.FakeNetworkCaptureRuleStore
import io.embrace.android.embracesdk.fakes.FakeOrdinalStore
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSessionPartTracker
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.fakes.FakeVersionChecker
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.fakeApplication
import io.embrace.android.embracesdk.fakes.fakeContext
import io.embrace.android.embracesdk.fakes.injection.FakeWorkerThreadPool
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParents
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.network.NetworkSpanParent
import io.embrace.android.embracesdk.network.http.HttpRequestInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import java.io.File

internal class InstrumentationFactoriesTest {

    private lateinit var initServices: TestInitServices

    @Before
    fun setUp() {
        initServices = TestInitServices(otelSdkMode = OtelSdkMode.COMPAT)
    }

    @Test
    fun `test default behavior`() {
        val configService = FakeConfigService()
        val destination = FakeTelemetryDestination()
        val deliveredAeiStore = FakeDeliveredAeiStore()
        val networkCaptureRuleStore = FakeNetworkCaptureRuleStore()
        val sdkStorage = testSdkStorage(File("unused"))
        val args = createArgs(
            configService = configService,
            destination = destination,
            deliveredAeiStore = deliveredAeiStore,
            networkCaptureRuleStore = networkCaptureRuleStore,
            sdkStorage = sdkStorage,
        )
        assertEquals(initServices.clock.now() - SDK_STARTED_AGO_MS, args.processStartTimeMs)
        assertSame(configService, args.configService)
        assertSame(destination, args.destination)
        assertSame(sdkStorage, args.sdkStorage)

        assertSame(deliveredAeiStore, args.deliveredAeiStore)
        assertSame(networkCaptureRuleStore, args.networkCaptureRuleStore)

        // a service that isn't found is returned as null each time rather than throwing
        assertNull(args.systemService<Any>("no-such-service"))
        assertNull(args.systemService<Any>("no-such-service"))
    }

    @Test
    fun `the platform is asked for the process start only with the newer state model on and an OS version that has the figure`() {
        // in these tests the platform's figure works out as the present
        val now = initServices.clock.now()
        fun processStart(newerModel: Boolean, osHasFigure: Boolean, sdkStart: Long) = createArgs(
            configService = FakeConfigService(stateV2Enabled = newerModel),
            versionChecker = FakeVersionChecker(osHasFigure),
            sdkStartTimeMs = sdkStart,
        ).processStartTimeMs

        // the platform's figure is taken when the SDK is made out to have started after it
        val later = now + SDK_STARTED_AGO_MS
        assertEquals(now, processStart(newerModel = true, osHasFigure = true, sdkStart = later))
        assertEquals(later, processStart(newerModel = true, osHasFigure = false, sdkStart = later))
        assertEquals(later, processStart(newerModel = false, osHasFigure = true, sdkStart = later))

        // and is never taken when it is after the SDK's own start
        val earlier = now - SDK_STARTED_AGO_MS
        assertEquals(earlier, processStart(newerModel = true, osHasFigure = true, sdkStart = earlier))
    }

    private fun createArgs(
        configService: ConfigService = FakeConfigService(),
        destination: FakeTelemetryDestination = FakeTelemetryDestination(),
        deliveredAeiStore: FakeDeliveredAeiStore = FakeDeliveredAeiStore(),
        networkCaptureRuleStore: FakeNetworkCaptureRuleStore = FakeNetworkCaptureRuleStore(),
        sdkStorage: SdkStorage = testSdkStorage(File("unused")),
        versionChecker: VersionChecker = FakeVersionChecker(true),
        sdkStartTimeMs: Long = initServices.clock.now() - SDK_STARTED_AGO_MS,
    ): InstrumentationArgs {
        val application = fakeApplication()
        return createInstrumentationArgs(
            configService = configService,
            destination = destination,
            errorHandler = initServices.errorHandler,
            clock = initServices.clock,
            versionChecker = versionChecker,
            systemInfo = initServices.systemInfo,
            context = fakeContext(application),
            application = application,
            deliveredAeiStoreProvider = { deliveredAeiStore },
            networkCaptureRuleStoreProvider = { networkCaptureRuleStore },
            serializer = initServices.jsonSerializer,
            uuidSource = initServices.uuidSource,
            ordinalStore = FakeOrdinalStore(),
            processIdentifier = "pid",
            processStateTracker = FakeProcessStateTracker(),
            navigationTrackingService = FakeNavigationTrackingService(),
            telemetryService = initServices.telemetryService,
            workerThreadPool = FakeWorkerThreadPool(
                fakeInitServices = initServices,
                testWorkers = listOf(Worker.Background.NonIoRegWorker),
            ),
            sessionPartTracker = FakeSessionPartTracker(),
            userSessionPropertiesService = FakeUserSessionPropertiesService(),
            userSessionIdsProvider = { null },
            activeSessionIdsProvider = { FakeSessionIdsProvider().getActiveSessionIds() },
            crashMarkerFileProvider = { File("unused") },
            sdkStorage = sdkStorage,
            eventBus = EventBus(initServices.errorHandler),
            networkSpanParents = object : NetworkSpanParents {
                override fun currentParent(): NetworkSpanParent? = null
                override fun appDecision(request: HttpRequestInfo): NetworkSpanParent = NetworkSpanParent.USE_DEFAULT
            },
            sdkStartTimeMs = sdkStartTimeMs,
        )
    }

    private companion object {
        const val SDK_STARTED_AGO_MS = 500L
    }
}
