package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.KeyedStateDataSource
import io.embrace.android.embracesdk.fakes.fakeContext
import io.embrace.android.embracesdk.fakes.unimplemented
import io.embrace.android.embracesdk.internal.api.delegate.HostedSdkInternalInterfaceImpl
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.capture.state.StateRecorder
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

internal class HostedSdkInternalInterfaceImplTest {

    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var hostedSdkVersionInfo: HostedSdkVersionInfo
    private lateinit var impl: HostedSdkInternalInterfaceImpl

    @Before
    fun setUp() {
        telemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        hostedSdkVersionInfo = createHostedSdkVersionInfo(AppFramework.FLUTTER, FakePersistedSdkStateStore(), errorHandler)
        impl = HostedSdkInternalInterfaceImpl(
            logsApi = unimplemented(),
            configService = FakeConfigService(),
            resourceSource = FakeEnvelopeResourceSource(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { error("rn bundle id tracker failure") },
            hostedSdkVersionInfo = hostedSdkVersionInfo,
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            standingStateDeclaration = { null },
        )
    }

    @Test
    fun `internal api usage is recorded`() {
        impl.addEnvelopeResource("key", "value")
        impl.setHostedPlatformVersion("3.0")
        impl.setHostedSdkVersion("1.0")
        impl.isNetworkSpanForwardingEnabled()
        assertEquals(
            listOf("add_envelope_resource", "set_hosted_platform_version", "set_hosted_sdk_version"),
            telemetryService.apiCalls,
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun `deprecated version setters update hosted sdk version info`() {
        impl.setReactNativeSdkVersion("1.0")
        impl.setReactNativeVersionNumber("0.7")
        assertEquals("1.0", hostedSdkVersionInfo.hostedSdkVersion)
        assertEquals("0.7", hostedSdkVersionInfo.hostedPlatformVersion)

        impl.setEmbraceFlutterSdkVersion("2.0")
        impl.setDartVersion("3.0")
        assertEquals("2.0", hostedSdkVersionInfo.hostedSdkVersion)
        assertEquals("3.0", hostedSdkVersionInfo.hostedPlatformVersion)

        assertEquals(
            listOf(
                "set_react_native_sdk_version",
                "set_react_native_version_number",
                "set_embrace_flutter_sdk_version",
                "set_dart_version",
            ),
            telemetryService.apiCalls,
        )
    }

    @Test
    fun `sdk exceptions are reported and a fallback is returned`() {
        impl.setJavaScriptBundleUrl(fakeContext(), "url")
        impl.logHandledUnityException("name", "message", null)
        assertEquals(listOf("set_javascript_bundle_url", "log_handled_unity_exception"), telemetryService.apiCalls)
        assertEquals(
            listOf(SdkErrorType.PublicApiFail.toString(), SdkErrorType.PublicApiFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    @Test
    fun `a state report reaches the data source whose declaration was accepted, whichever was registered first`() {
        val configService = FakeConfigService(stateV2Enabled = true)
        val args = FakeInstrumentationArgs(configService = configService, telemetryService = telemetryService)
        val recorder = StateRecorder(args.clock, telemetryService)
        args.eventBus.addHandler(StateDeclaration.KEY, recorder::onDeclaration)
        args.eventBus.addHandler(StateUpdate.KEY, recorder::onUpdate)

        // the data source that is registered second declares the state first, so the other one's declaration is turned down
        val accepted = KeyedStateDataSource(args)
        accepted.onDataCaptureEnabled()
        val registry = InstrumentationRegistryImpl(errorHandler)
        registry.add { KeyedStateDataSource(args) }
        registry.add { accepted }
        // the one turned down had its declaration and then its first value refused
        assertEquals(listOf("state_declaration", "state_undeclared_update"), telemetryService.appliedLimits.map { it.first })
        telemetryService.appliedLimits.clear()

        val hosted = HostedSdkInternalInterfaceImpl(
            logsApi = unimplemented(),
            configService = configService,
            resourceSource = FakeEnvelopeResourceSource(),
            instrumentationRegistry = registry,
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { error("rn bundle id tracker failure") },
            hostedSdkVersionInfo = hostedSdkVersionInfo,
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            standingStateDeclaration = recorder::standingDeclaration,
        )
        hosted.reportState(KeyedStateDataSource.STATE_NAME, "from the hosted side", args.clock.now())

        assertEquals("from the hosted side", recorder.current().valueOf(KeyedStateDataSource.STATE_NAME)?.text)
        assertEquals(emptyList<String>(), telemetryService.appliedLimits.map { it.first })
    }

    @Test
    fun `network span forwarding defaults to disabled when the sdk throws`() {
        val throwingImpl = HostedSdkInternalInterfaceImpl(
            logsApi = unimplemented(),
            configService = unimplemented(),
            resourceSource = unimplemented(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { unimplemented() },
            hostedSdkVersionInfo = unimplemented(),
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            standingStateDeclaration = { null },
        )
        assertFalse(throwingImpl.isNetworkSpanForwardingEnabled())
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }
}
