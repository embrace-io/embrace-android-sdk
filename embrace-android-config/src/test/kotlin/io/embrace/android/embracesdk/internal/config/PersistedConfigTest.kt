package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.config.remote.NetworkCaptureRuleRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigHttpResponse
import io.embrace.android.embracesdk.internal.config.store.RemoteConfigStoreImpl
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class PersistedConfigTest {

    @get:Rule
    val temporaryFolder: TemporaryFolder = TemporaryFolder()

    private val serializer = TestPlatformSerializer()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Test
    fun `remote config is loaded from disk`() {
        val cfg = RemoteConfig(threshold = 92)
        val persistedConfig = createPersistedConfig(persisted = cfg)
        assertEquals(cfg, persistedConfig.remoteConfig)
    }

    @Test
    fun `remote config is null when nothing was persisted`() {
        assertNull(createPersistedConfig().remoteConfig)
    }

    @Test
    fun `kotlin sdk enabled by remote config`() {
        val persistedConfig = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f)),
        )
        assertTrue(persistedConfig.otelBehavior.shouldUseKotlinSdk())
    }

    @Test
    fun `kotlin sdk disabled by remote config overrides local flag`() {
        val persistedConfig = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 0f)),
            localEnabled = true,
        )
        assertFalse(persistedConfig.otelBehavior.shouldUseKotlinSdk())
    }

    @Test
    fun `kotlin sdk falls back to local flag when remote config absent`() {
        assertTrue(createPersistedConfig(localEnabled = true).otelBehavior.shouldUseKotlinSdk())
        assertFalse(createPersistedConfig(localEnabled = false).otelBehavior.shouldUseKotlinSdk())
    }

    @Test
    fun `persisted remote change between launches flips selection on next launch`() {
        val storageDir = temporaryFolder.newFolder()
        val firstLaunch = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 0f)),
            localEnabled = true,
            storageDir = storageDir,
        )
        assertFalse(firstLaunch.otelBehavior.shouldUseKotlinSdk())

        val nextLaunch = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f)),
            localEnabled = false,
            storageDir = storageDir,
        )
        assertTrue(nextLaunch.otelBehavior.shouldUseKotlinSdk())
    }

    @Test
    fun `kotlin sdk falls back to local flag when persisted config is unusable`() {
        val corruptDir = temporaryFolder.newFolder()
        File(corruptDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME).writeText("{not valid json")
        assertTrue(createPersistedConfig(localEnabled = true, storageDir = corruptDir).otelBehavior.shouldUseKotlinSdk())

        val noAppId = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 0f)),
            localEnabled = true,
            appId = null,
        )
        assertTrue(noAppId.otelBehavior.shouldUseKotlinSdk())
    }

    @Test
    fun `device id sourced from state store when not co-cached`() {
        val store =
            FakePersistedSdkStateStore(PersistedSdkState(deviceId = "persisted-device-id", installTimestampMs = 0L))
        val persistedConfig = createPersistedConfig(store = lazyOf(store))
        assertEquals("persisted-device-id", persistedConfig.deviceId)
    }

    @Test
    fun `persisted config ignored entirely when there is no app id`() {
        val persistedConfig = createPersistedConfig(
            persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f)),
            appId = null,
        )
        assertTrue(persistedConfig.onlyOtelExportEnabled)
        assertNull(persistedConfig.store)
        assertNull(persistedConfig.remoteConfig)
        assertFalse(persistedConfig.otelBehavior.shouldUseKotlinSdk())
    }

    /**
     * [ConfigServiceImpl] decides whether to build an HTTP config source from
     * [PersistedConfig.onlyOtelExportEnabled] while the store here is built from the same flag. If the
     * two ever disagree the scheduled config request throws on `checkNotNull` and cancels itself, so
     * pin them to one another.
     */
    @Test
    fun `store presence is the inverse of onlyOtelExportEnabled`() {
        createPersistedConfig(appId = "abcde").run {
            assertFalse(onlyOtelExportEnabled)
            assertNotNull(store)
        }
        createPersistedConfig(appId = null).run {
            assertTrue(onlyOtelExportEnabled)
            assertNull(store)
        }
    }

    @Test
    fun `device id sourced from the binary cache`() {
        val persistedConfig = createPersistedConfig(
            persisted = RemoteConfig(threshold = 92),
            cachedDeviceId = "cached-device-id",
        )
        assertEquals("cached-device-id", persistedConfig.deviceId)
    }

    @Test
    fun `corrupt config on disk degrades to no config rather than throwing`() {
        val storageDir = temporaryFolder.newFolder()
        File(storageDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME).writeText("!!! not json !!!")
        File(storageDir, PersistedConfig.CACHED_CONFIG_FILE_NAME).writeBytes(ByteArray(8))

        val persistedConfig = createPersistedConfig(storageDir = storageDir)

        assertNull(persistedConfig.response)
        assertNull(persistedConfig.remoteConfig)
        assertFalse(persistedConfig.otelBehavior.shouldUseKotlinSdk())
        assertEquals("RemoteConfigStoreFail", errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `state store is not touched when the config is never read`() {
        var resolved = false
        val store = lazy {
            resolved = true
            FakePersistedSdkStateStore()
        }
        createPersistedConfig(store = store)
        assertFalse(resolved)
    }

    @Test
    fun `state store is not touched when the binary cache supplies the device id`() {
        var resolved = false
        val store = lazy {
            resolved = true
            FakePersistedSdkStateStore()
        }
        val persistedConfig = createPersistedConfig(
            persisted = RemoteConfig(threshold = 92),
            cachedDeviceId = "cached-device-id",
            store = store,
        )

        assertEquals("cached-device-id", persistedConfig.deviceId)
        assertFalse(resolved)
    }

    @Test
    fun `network capture rules are read without touching the state store`() {
        var resolved = false
        val store = lazy {
            resolved = true
            FakePersistedSdkStateStore()
        }
        val rule = NetworkCaptureRuleRemoteConfig(
            id = "rule",
            duration = null,
            method = "GET",
            urlRegex = "x",
            maxCount = 5,
        )
        val persistedConfig = createPersistedConfig(
            persisted = RemoteConfig(networkCaptureRules = setOf(rule)),
            store = store,
        )
        assertEquals(mapOf("rule" to 5), persistedConfig.networkCaptureRuleMaxCounts())
        assertFalse(resolved)
    }

    private fun createPersistedConfig(
        persisted: RemoteConfig? = null,
        localEnabled: Boolean = false,
        appId: String? = "abcde",
        store: Lazy<FakePersistedSdkStateStore> = lazyOf(FakePersistedSdkStateStore()),
        cachedDeviceId: String? = null,
        storageDir: File = temporaryFolder.newFolder(),
    ): PersistedConfig {
        if (persisted != null && cachedDeviceId != null) {
            RemoteConfigStoreImpl(
                serializer = serializer,
                storageDir = storageDir,
                deviceIdProvider = { cachedDeviceId },
                deliveredAtProvider = { 1L },
                errorHandler = errorHandler,
            ).saveResponse(ConfigHttpResponse(persisted, "etag"))
        } else if (persisted != null) {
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
            stateStore = store,
            clock = FakeClock(),
            errorHandler = errorHandler,
        )
    }
}
