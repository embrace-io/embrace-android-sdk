// Target path: embrace-android-config/src/test/kotlin/io/embrace/android/embracesdk/internal/config/RedTeamOtelConfigSelectionTest.kt
// Run command: ./gradlew :embrace-android-config:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.config.RedTeamOtelConfigSelectionTest"
package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class RedTeamOtelConfigSelectionTest {

    @get:Rule
    val temporaryFolder: TemporaryFolder = TemporaryFolder()

    private val serializer = TestPlatformSerializer()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    // C6 case 1.3: remote pct_enabled = 100 overrides local false
    @Test
    fun `C6_1_3 remote pct_enabled 100 enables kotlin sdk even when local flag is false`() {
        val cfg = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f)),
            localEnabled = false,
        )
        assertTrue(cfg.otelBehavior.shouldUseKotlinSdk())
    }

    // C6 cases 1.7, 1.8, 1.9 under the new default (localEnabled = true)
    @Test
    fun `C6_1_7_to_1_9 first launch corrupt file and no appId fall back to default localEnabled true`() {
        // 1.7 first launch
        assertTrue(createPersistedConfig(persisted = null, localEnabled = true).otelBehavior.shouldUseKotlinSdk())

        // 1.8 corrupt persisted config on disk
        val corruptDir = temporaryFolder.newFolder("corrupt")
        File(corruptDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME).writeText("{not valid json")
        val corruptCfg = createPersistedConfig(persisted = null, localEnabled = true, storageDir = corruptDir)
        assertTrue(corruptCfg.otelBehavior.shouldUseKotlinSdk())

        // 1.9 no appId ignores persisted remote disable and falls back to local default true
        val noAppIdCfg = createPersistedConfig(
            appId = null,
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 0f)),
            localEnabled = true,
        )
        assertTrue(noAppIdCfg.otelBehavior.shouldUseKotlinSdk())
    }

    // C6 case 1.6: remote value changing between launches takes effect on the next launch
    @Test
    fun `C6_1_6 persisted remote config change between launches flips selection on next launch`() {
        val dir = temporaryFolder.newFolder("launches")
        assertFalse(
            createPersistedConfig(
                persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 0f)),
                localEnabled = true,
                storageDir = dir,
            ).otelBehavior.shouldUseKotlinSdk(),
        )
        assertTrue(
            createPersistedConfig(
                persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f)),
                localEnabled = true,
                storageDir = dir,
            ).otelBehavior.shouldUseKotlinSdk(),
        )
    }

    private fun createPersistedConfig(
        persisted: RemoteConfig? = null,
        localEnabled: Boolean = true,
        appId: String? = "abcde",
        storageDir: File = temporaryFolder.newFolder(),
    ): PersistedConfig {
        if (persisted != null) {
            File(storageDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME).outputStream().buffered().use {
                serializer.toJson(persisted, RemoteConfig.serializer(), it)
            }
        }
        return PersistedConfig(
            serializer = serializer,
            storageDir = storageDir,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(otelKotlinSdkEnabled = localEnabled),
                project = FakeProjectConfig(appId = appId),
            ),
            stateStore = lazyOf(FakePersistedSdkStateStore(PersistedSdkState("device-1", 0L))),
            clock = FakeClock(),
            errorHandler = errorHandler,
        )
    }
}
