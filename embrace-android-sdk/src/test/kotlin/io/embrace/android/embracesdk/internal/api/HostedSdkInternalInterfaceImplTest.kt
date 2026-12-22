package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.unimplemented
import io.embrace.android.embracesdk.internal.api.delegate.HostedSdkInternalInterfaceImpl
import io.embrace.android.embracesdk.internal.api.delegate.ReportedScreenTracker
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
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
        hostedSdkVersionInfo = createHostedSdkVersionInfo(AppFramework.Flutter, FakePersistedSdkStateStore(), errorHandler)
        impl = HostedSdkInternalInterfaceImpl(
            configService = FakeConfigService(),
            resourceSource = FakeEnvelopeResourceSource(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { error("rn bundle id tracker failure") },
            hostedSdkVersionInfo = hostedSdkVersionInfo,
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            reportedScreenTracker = ReportedScreenTracker(
                clock = FakeClock(),
                eventBus = EventBus(FakeErrorHandler()),
                errorHandler = FakeErrorHandler(),
                versionChecker = BuildVersionChecker,
                postToMainThread = {},
            ),
        )
    }

    @Test
    fun `internal api usage is recorded`() {
        impl.addEnvelopeResource("key", "value")
        impl.setHostedPlatformVersion("3.0")
        impl.setHostedSdkVersion("1.0")
        impl.isNetworkSpanForwardingEnabled()
        impl.startScreen("Home", null)
        impl.stopScreen()
        assertEquals(
            listOf("add_envelope_resource", "set_hosted_platform_version", "set_hosted_sdk_version", "start_screen", "stop_screen"),
            telemetryService.apiCalls,
        )
    }

    @Test
    fun `sdk exceptions are reported and a fallback is returned`() {
        impl.setJavaScriptBundleUrl("url")
        assertEquals(listOf("set_javascript_bundle_url"), telemetryService.apiCalls)
        assertEquals(
            listOf(SdkErrorType.PublicApiFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    @Test
    fun `network span forwarding defaults to disabled when the sdk throws`() {
        val throwingImpl = HostedSdkInternalInterfaceImpl(
            configService = unimplemented(),
            resourceSource = unimplemented(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { unimplemented() },
            hostedSdkVersionInfo = unimplemented(),
            errorHandler = errorHandler,
            telemetryService = telemetryService,
            reportedScreenTracker = ReportedScreenTracker(
                clock = FakeClock(),
                eventBus = EventBus(FakeErrorHandler()),
                errorHandler = FakeErrorHandler(),
                versionChecker = BuildVersionChecker,
                postToMainThread = {},
            ),
        )
        assertFalse(throwingImpl.isNetworkSpanForwardingEnabled())
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }
}
