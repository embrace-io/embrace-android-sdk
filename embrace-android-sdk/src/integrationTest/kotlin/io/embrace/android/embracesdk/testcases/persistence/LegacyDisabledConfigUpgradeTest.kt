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
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.io.File

/**
 * Belongs at:
 * embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/persistence/LegacyDisabledConfigUpgradeTest.kt
 *
 * A 9.x install whose stored remote config disables the SDK upgrades, and the config request of the upgrade launch
 * yields no config (modelled by a body the SDK can't parse; offline is the same: nothing is saved). The second launch
 * must still be disabled, as it is on 9.5.0, where the config stays in filesDir/embrace_remote_config.
 *
 * Expected at 618d0b782: the second runTest fails "SDK did not start in integration test. expected:<false> but
 * was:<true>", because the prefs migration of the disabled launch wrote ordinals.bin, so the second launch reads the
 * config from xcor/remote_config only, finds none, and runs on defaults.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class LegacyDisabledConfigUpgradeTest(
    otelSdkMode: OtelSdkMode,
) {

    private val ctx: Context by lazy { ApplicationProvider.getApplicationContext() }

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { EmbraceSetupInterface() }

    @Test
    fun `F3 an SDK disabled by its 9x config stays disabled on the launch after an upgrade launch that fetched no config`() {
        // upgrade launch: the 9.x config, read where 9.x left it, disables the SDK
        testRule.runTest(
            persistRemoteConfig = false,
            serverResponseConfigJson = UNPARSEABLE_CONFIG,
            expectSdkToStart = false,
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
                writeLegacyFile("embrace/embrace_crash_marker", "1".toByteArray())
                writeLegacyFile(
                    "embrace_remote_config/${PersistedConfig.CONFIG_RESPONSE_FILE_NAME}",
                    TestPlatformSerializer().toJson(RemoteConfig(threshold = 0), RemoteConfig.serializer()).toByteArray(),
                )
            },
            testCaseAction = { awaitMigrationMarker() },
        )

        // next launch: nothing has re-enabled the SDK, so it must still be disabled
        testRule.runTest(
            persistRemoteConfig = false,
            serverResponseConfigJson = UNPARSEABLE_CONFIG,
            expectSdkToStart = false,
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            testCaseAction = {},
        )
    }

    private fun awaitMigrationMarker() {
        val marker = testSdkStorage(ctx).path(SdkDir.InstallState) / SdkStorageLayout.ORDINALS_FILE_NAME
        waitUntilConditionMet(waitTimeMs = 5_000, dataProvider = { marker.toFile().exists() }, condition = { it })
    }

    private fun writeLegacyFile(path: String, bytes: ByteArray) {
        File(ctx.filesDir, path).apply {
            checkNotNull(parentFile).mkdirs()
            writeBytes(bytes)
        }
    }

    internal companion object {
        const val UNPARSEABLE_CONFIG = "{"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
