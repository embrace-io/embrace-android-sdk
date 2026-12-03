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
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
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
            stateRecorder = null,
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

    @Test
    fun `reportState is a no-op without a recorder`() {
        impl.reportState("test", "value", 1L)
        impl.reportState(null, null, 1L)

        assertEquals(emptyList<String>(), telemetryService.apiCalls)
        assertEquals(emptyList<String>(), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `reportState records api usage and tolerates nulls`() {
        val clock = FakeClock()
        val recorder = StateRecorder(clock, telemetryService) { "process" }
        val recording = HostedSdkInternalInterfaceImpl(
            logsApi = unimplemented(),
            configService = FakeConfigService(),
            resourceSource = FakeEnvelopeResourceSource(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { error("rn bundle id tracker failure") },
            hostedSdkVersionInfo = hostedSdkVersionInfo,
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            stateRecorder = recorder,
        )
        recording.reportState("nothing-declared-this", "value", clock.now())
        recording.reportState(null, null, clock.now())

        assertEquals(listOf("report_state", "report_state"), telemetryService.apiCalls)
        // unknown and null names both count as undeclared updates
        assertEquals(
            List(2) { StateCount.UNDECLARED_UPDATE.telemetryName },
            telemetryService.appliedLimits.map { it.first },
        )
        assertEquals(0L, recorder.current().sequence)
        assertEquals(emptyList<String>(), errorHandler.sdkErrorMessages.map { it.msg })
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
            stateRecorder = null,
        )
        assertFalse(throwingImpl.isNetworkSpanForwardingEnabled())
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }
}
