package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.unimplemented
import io.embrace.android.embracesdk.internal.api.delegate.HostedSdkInternalInterfaceImpl
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.payload.AppFramework
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

internal class UnityInternalInterfaceImplTest {

    private lateinit var hostedSdkVersionInfo: HostedSdkVersionInfo
    private lateinit var impl: HostedSdkInternalInterfaceImpl
    private lateinit var errorHandler: ErrorHandler

    @Before
    fun setUp() {
        errorHandler = FakeErrorHandler()
        hostedSdkVersionInfo = createHostedSdkVersionInfo(AppFramework.Unity, FakePersistedSdkStateStore(), errorHandler)
        impl = HostedSdkInternalInterfaceImpl(
            configService = unimplemented(),
            resourceSource = unimplemented(),
            instrumentationRegistry = unimplemented(),
            serializer = unimplemented(),
            rnBundleIdTracker = lazy { unimplemented() },
            hostedSdkVersionInfo = hostedSdkVersionInfo,
            errorHandler = errorHandler,
            telemetryService = FakeInternalTelemetryService(),
        )
    }

    @Test
    fun testSetUnityBuildGuid() {
        impl.setUnityBuildGuid("buildGuid")
        impl.setUnityBuildGuid(null)
        impl.setUnityBuildGuid("")
        assertEquals("buildGuid", hostedSdkVersionInfo.unityBuildIdNumber)
    }
}
