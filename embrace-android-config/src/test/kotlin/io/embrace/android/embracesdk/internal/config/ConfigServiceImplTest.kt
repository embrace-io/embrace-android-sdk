package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeRemoteConfigSource
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigHttpResponse
import io.embrace.android.embracesdk.internal.config.store.RemoteConfigStoreImpl
import io.embrace.android.embracesdk.internal.payload.AppFramework
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

internal class ConfigServiceImplTest {

    private val serializer = TestPlatformSerializer()
    private lateinit var service: ConfigServiceImpl
    private lateinit var remoteConfig: RemoteConfig

    /**
     * Setup before each test.
     */
    @Before
    fun setup() {
        remoteConfig = RemoteConfig()
        service = createService()
        assertFalse(service.isOnlyUsingOtelExporters())
    }

    @Test
    fun `test app framework`() {
        assertEquals(AppFramework.NATIVE, service.appFramework)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testEmptyAppId() {
        createService(appId = null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testNullAppId() {
        createService(appId = null)
    }

    @Test
    fun testNoAppIdRequiredWithExporters() {
        val service = createService(hasConfiguredExporters = { true }, appId = null)
        assertNotNull(service)
        assertTrue(service.isOnlyUsingOtelExporters())
    }

    @Test
    fun `no pct rollouts reported without remote config`() {
        assertEquals(emptyList<String>(), service.enabledPctRollouts)
    }

    @Test
    fun `kotlin sdk rollout reported only when the device runs it under a partial rollout`() {
        mapOf(1f to false, 50f to true, 100f to false).forEach { (pct, expected) ->
            val service = createService(
                persisted = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = pct)),
            )
            assertEquals("pct=$pct", expected, "okt" in service.enabledPctRollouts)
        }
    }

    @Test
    fun `the state journal is off by default and runs only where its rollout and all it is built on are on`() {
        val allOn = RemoteConfig(
            pctStateJournalEnabled = 100f,
            pctMultiFilePersistenceEnabled = 100f,
            otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f),
        )
        assertTrue(createService(persisted = allOn).isStateJournalEnabled())
        assertFalse(service.isStateJournalEnabled())
        listOf(
            allOn.copy(pctStateJournalEnabled = null),
            allOn.copy(pctStateJournalEnabled = 0f),
            allOn.copy(pctStateCaptureEnabledV2 = 0f),
            allOn.copy(pctMultiFilePersistenceEnabled = 0f),
            allOn.copy(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 0f)),
        ).forEach { config ->
            assertFalse(config.toString(), createService(persisted = config).isStateJournalEnabled())
        }
    }

    @Test
    fun `the state journal's rollout is reported only while partial, and only by a device that runs the journal`() {
        val others = RemoteConfig(
            pctMultiFilePersistenceEnabled = 100f,
            otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f),
        )
        mapOf(1f to false, 50f to true, 100f to false).forEach { (pct, expected) ->
            val service = createService(persisted = others.copy(pctStateJournalEnabled = pct))
            assertEquals("pct=$pct", expected, "ast" in service.enabledPctRollouts)
        }
        val withoutMultiFile = others.copy(pctStateJournalEnabled = 50f, pctMultiFilePersistenceEnabled = 0f)
        assertFalse("ast" in createService(persisted = withoutMultiFile).enabledPctRollouts)
    }

    /**
     * Create a new instance of the [ConfigServiceImpl]
     */
    private fun createService(
        hasConfiguredExporters: () -> Boolean = { false },
        appId: String? = "AbCdE",
        persisted: RemoteConfig? = null,
    ): ConfigServiceImpl {
        val instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = appId))
        val storageDir = Files.createTempDirectory("tmp").toFile()
        if (persisted != null) {
            RemoteConfigStoreImpl(
                serializer = serializer,
                storageDir = storageDir,
                deviceIdProvider = { DEVICE_ID },
                deliveredAtProvider = { 1L },
                errorHandler = FakeErrorHandler(),
            ).saveResponse(ConfigHttpResponse(persisted, "etag"))
        }
        return ConfigServiceImpl(
            instrumentedConfig = instrumentedConfig,
            persistedConfig = PersistedConfig(
                serializer = serializer,
                storageDir = storageDir,
                instrumentedConfig = instrumentedConfig,
                stateStore = lazyOf(FakePersistedSdkStateStore()),
                clock = FakeClock(),
                errorHandler = FakeErrorHandler(),
            ),
            worker = fakeBackgroundWorker(),
            serializer = serializer,
            remoteConfigSource = FakeRemoteConfigSource(),
            primaryAbi = "arm64-v8a",
            errorHandler = FakeErrorHandler(),
            hasConfiguredOtlpExport = hasConfiguredExporters,
        )
    }

    private companion object {
        const val DEVICE_ID = "07D85B44E4E245F4A30E559BFC0D0739"
    }
}
