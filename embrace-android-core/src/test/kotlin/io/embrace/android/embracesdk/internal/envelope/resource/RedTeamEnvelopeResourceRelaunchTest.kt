package io.embrace.android.embracesdk.internal.envelope.resource

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeDevice
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.capture.metadata.AppEnvironment
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.payload.AppFramework
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Belongs at: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/envelope/resource/RedTeamEnvelopeResourceRelaunchTest.kt
 * Red-team test for F12: a second launch builds its envelope before the hosted layer reports, and the install state
 * (shared between the two launches) is all it has.
 */
internal class RedTeamEnvelopeResourceRelaunchTest {

    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val installState = FakePersistedSdkStateStore()

    private fun launch(framework: AppFramework) = EnvelopeResourceSourceImpl(
        FakeConfigService(),
        createHostedSdkVersionInfo(framework, installState, errorHandler),
        AppEnvironment.Environment.Prod,
        FakeDevice(),
        "",
        53,
        { null },
        { null },
        { false },
        errorHandler,
    )

    @Test
    fun `F12 the Unity build id of the previous launch is on an early envelope`() {
        launch(AppFramework.Unity).add("unity_build_id", "guid-1")

        val early = launch(AppFramework.Unity).getEnvelopeResource()

        assertEquals("guid-1", early.extras.get("unity_build_id"))
    }

    @Test
    fun `F12 the JavaScript patch number of the previous launch is on an early envelope`() {
        launch(AppFramework.ReactNative).add("javascript_patch_number", "7")

        val early = launch(AppFramework.ReactNative).getEnvelopeResource()

        assertEquals("7", early.extras.get("javascript_patch_number"))
    }
}
