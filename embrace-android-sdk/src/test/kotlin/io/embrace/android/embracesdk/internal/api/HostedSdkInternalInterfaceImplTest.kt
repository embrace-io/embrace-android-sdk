package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.fakeContext
import io.embrace.android.embracesdk.fakes.unimplemented
import io.embrace.android.embracesdk.internal.api.delegate.HostedSdkInternalInterfaceImpl
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorderImpl
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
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
        )
        assertFalse(throwingImpl.isNetworkSpanForwardingEnabled())
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `reportState is a no-op without a recorder and does not count as an API call`() {
        impl.reportState("screen-automatic", "Home", 0)
        assertEquals(emptyList<String>(), telemetryService.apiCalls)
        assertEquals(emptyList<Any>(), telemetryService.appliedLimits)
    }

    @Test
    fun `a state report reaches the receiver its declaration carries and every call is counted`() {
        val recorder = StateRecorderImpl(FakeClock(), telemetryService, null, { "test-process" })
        val received = mutableListOf<Pair<String, Long>>()
        recorder.onDeclaration(
            StateDeclaration("hosted", limit = 10, keys = emptyList(), hostedReceiver = { text, time -> received.add(text to time) }),
        )
        recorder.onDeclaration(StateDeclaration("platform-only", limit = 10, keys = emptyList()))
        val withRecorder = HostedSdkInternalInterfaceImpl(
            logsApi = unimplemented(),
            configService = FakeConfigService(),
            resourceSource = FakeEnvelopeResourceSource(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { unimplemented() },
            hostedSdkVersionInfo = hostedSdkVersionInfo,
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            stateRecorder = recorder,
        )

        withRecorder.reportState("hosted", "Home", 1_234)
        withRecorder.reportState("unknown", "Home", 1_234)
        withRecorder.reportState("platform-only", "", 1_234)

        assertEquals(listOf("Home" to 1_234L), received)
        assertEquals(List(3) { "report_state" }, telemetryService.apiCalls)
        assertEquals(
            List(2) { "state_undeclared_update" to AppliedLimitType.DROP },
            telemetryService.appliedLimits,
        )
    }
}
