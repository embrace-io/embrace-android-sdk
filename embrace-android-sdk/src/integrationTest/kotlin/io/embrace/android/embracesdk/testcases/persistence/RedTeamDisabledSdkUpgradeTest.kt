package io.embrace.android.embracesdk.testcases.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.storage.SdkStorageLayout
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.io.File

/**
 * Red team, C1 file-backed storage and its migration, cases F1-14 and F1-29: a 9.x install whose remote config
 * disables the SDK (threshold 0) stays disabled on the launches after its upgrade, as it did on 9.5.0, where every
 * launch read `filesDir/embrace_remote_config`.
 *
 * Belongs at
 * embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/persistence/RedTeamDisabledSdkUpgradeTest.kt
 *
 * Run: ./gradlew :embrace-android-sdk:testReleaseUnitTest --tests "*RedTeamDisabledSdkUpgradeTest*"
 * (or whichever task runs the module's `integrationTest` source set, as for LegacyStorageUpgradeTest).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamDisabledSdkUpgradeTest(
    otelSdkMode: OtelSdkMode,
) {

    private val ctx: Context by lazy { ApplicationProvider.getApplicationContext() }
    private val disabledConfig = RemoteConfig(threshold = 0)

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode)

    @Test
    fun `a 9x install disabled by its config stays disabled on the launch after an upgrade launch that fetched no config`() {
        // the upgrade launch: 9.x left a config that disables the SDK, and the config fetch stores nothing (here a
        // response that fails to parse; a launch with no network stores nothing either)
        testRule.runTest(
            persistRemoteConfig = false,
            serverResponseConfigJson = """{"threshold":"not-a-number"}""",
            expectSdkToStart = false,
            setupAction = {
                writeLegacyConfig(disabledConfig)
                writeLegacyFile("embrace/embrace_crash_marker", "1".toByteArray())
                getFakeErrorHandler().throwOnSdkError = false
            },
            testCaseAction = {
                assertFalse(embrace.isStarted)
                // the prefs migration marks the install as migrated although nothing moved the 9.x config
                awaitMigrationMarker()
            },
            assertAction = {
                assertConfigRequested(1)
            },
        )
        assertTrue("the 9.x config was not left in place", legacyConfigFile().exists())
        assertFalse(
            "the failed fetch stored a config",
            File(testSdkStorage(ctx).path(SdkDir.RemoteConfig).toFile(), PersistedConfig.CONFIG_RESPONSE_FILE_NAME).exists(),
        )

        // the next launch: the server still disables the SDK, and the only config on disk is the 9.x one. The SDK
        // must not start. The rule fails with "SDK did not start in integration test" if it does.
        testRule.runTest(
            persistedRemoteConfig = disabledConfig,
            persistRemoteConfig = false,
            expectSdkToStart = false,
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
            },
            testCaseAction = {
                assertFalse(embrace.isStarted)
            },
        )
    }

    private fun awaitMigrationMarker() {
        val marker = testSdkStorage(ctx).path(SdkDir.InstallState) / SdkStorageLayout.ORDINALS_FILE_NAME
        waitUntilConditionMet(waitTimeMs = 5_000, dataProvider = { marker.toFile().exists() }, condition = { it })
    }

    private fun legacyConfigFile(): File =
        File(ctx.filesDir, "embrace_remote_config/${PersistedConfig.CONFIG_RESPONSE_FILE_NAME}")

    private fun writeLegacyConfig(config: RemoteConfig) {
        val json = TestPlatformSerializer().toJson(config, RemoteConfig.serializer())
        writeLegacyFile("embrace_remote_config/${PersistedConfig.CONFIG_RESPONSE_FILE_NAME}", json.toByteArray())
    }

    private fun writeLegacyFile(path: String, bytes: ByteArray) {
        File(ctx.filesDir, path).apply {
            checkNotNull(parentFile).mkdirs()
            writeBytes(bytes)
        }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
