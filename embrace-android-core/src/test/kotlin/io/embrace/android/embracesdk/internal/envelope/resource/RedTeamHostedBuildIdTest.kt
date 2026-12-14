package io.embrace.android.embracesdk.internal.envelope.resource

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeDevice
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.capture.metadata.AppEnvironment
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.store.HostedBuildId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Red team, C1 hosted build id persistence (#5239), cases A4-2 and A4-3.
 *
 * Belongs at
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/envelope/resource/RedTeamHostedBuildIdTest.kt
 *
 * Run: ./gradlew :embrace-android-core:testReleaseUnitTest --tests "*RedTeamHostedBuildIdTest*"
 */
internal class RedTeamHostedBuildIdTest {

    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    /**
     * A4-2 (what it replaced): the 9.5.0 setters ignored a null or empty build id, so an empty report did not replace
     * the id the previous launch persisted. #5239 says it "matches pre-existing behavior".
     */
    @Test
    fun `an empty build id does not replace the persisted one`() {
        val stateStore = FakePersistedSdkStateStore()
        createSource(stateStore).add(HostedBuildId.KEY_UNITY_BUILD_ID, "build-guid")

        val nextLaunch = createSource(stateStore)
        nextLaunch.add(HostedBuildId.KEY_UNITY_BUILD_ID, "")

        assertEquals(HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "build-guid"), stateStore.state.hostedBuildId)
        assertEquals("build-guid", createSource(stateStore).getEnvelopeResource().extras[HostedBuildId.KEY_UNITY_BUILD_ID])
    }

    /**
     * A4-3: both keys reported in one launch. The interface says both "persist across launches"; 9.5.0 kept each in
     * its own field.
     */
    @Test
    fun `both build ids reported in one launch are on the next launch's resource`() {
        val stateStore = FakePersistedSdkStateStore()
        createSource(stateStore).apply {
            add(HostedBuildId.KEY_UNITY_BUILD_ID, "build-guid")
            add(HostedBuildId.KEY_JAVASCRIPT_PATCH_NUMBER, "42")
        }

        val extras = createSource(stateStore).getEnvelopeResource().extras
        assertEquals("42", extras[HostedBuildId.KEY_JAVASCRIPT_PATCH_NUMBER])
        assertEquals("build-guid", extras[HostedBuildId.KEY_UNITY_BUILD_ID])
    }

    /**
     * A4-1: an extra that is not a build id is never persisted.
     */
    @Test
    fun `an unrelated extra is not on the next launch's resource`() {
        val stateStore = FakePersistedSdkStateStore()
        createSource(stateStore).add("key", "value")
        assertEquals(0, stateStore.updateCount)
        assertFalse(createSource(stateStore).getEnvelopeResource().extras.containsKey("key"))
    }

    private fun createSource(stateStore: FakePersistedSdkStateStore) = EnvelopeResourceSourceImpl(
        FakeConfigService(),
        createHostedSdkVersionInfo(AppFramework.Unity, stateStore, errorHandler),
        stateStore,
        AppEnvironment.Environment.Prod,
        FakeDevice(),
        "",
        53,
        { "fakeReactNativeBundleId" },
        { null },
        { false },
        errorHandler,
    )
}
