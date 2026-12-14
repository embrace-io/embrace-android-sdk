package io.embrace.android.embracesdk.injection

import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FilesDirApplication
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.injection.FakeWorkerThreadPool
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.injection.ConfigLoadServices
import io.embrace.android.embracesdk.internal.injection.DeferredOrdinalStore
import io.embrace.android.embracesdk.internal.injection.PreStartServices
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.storage.SdkStorageLayout
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.worker.Worker
import okio.FileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Red team, C1 file-backed storage and its migration: cases F1-14 and F1-29 (a launch that is already marked migrated
 * while the 9.x remote config was never moved) and A2-10 (two first calls on the deferred ordinal store).
 *
 * Belongs at
 * embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/injection/RedTeamConfigLoadServicesTest.kt
 *
 * Run: ./gradlew :embrace-android-sdk:testReleaseUnitTest --tests "*RedTeamConfigLoadServicesTest*"
 */
internal class RedTeamConfigLoadServicesTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    /**
     * An upgrade launch that never calls moveLegacyTelemetry, as when the 9.x config disables the SDK and
     * createSdkInstance returns before RealSdkInstanceFactory runs, still writes `ordinals.bin` through the prefs
     * migration. The next launch must serve the 9.x config, which is the only one on disk, as 9.5.0 did.
     */
    @Test
    fun `a migrated launch serves the 9x config that no launch has moved`() {
        val context = FilesDirApplication(tempDir.newFolder())
        File(context.filesDir, "embrace").mkdirs()
        val legacy = File(context.filesDir, "embrace_remote_config").apply { mkdirs() }
        File(legacy, PersistedConfig.CONFIG_RESPONSE_FILE_NAME).writeText(
            """{"network_capture":[{"id":"rule","duration":null,"method":"GET","url":"embrace.io","max_count":3}]}""",
        )

        // the upgrade launch reads the 9.x config in place, and is marked migrated without a telemetry move
        val first = createSystemServices(context)
        assertEquals(mapOf("rule" to 3), first.persistedConfig.networkCaptureRuleMaxCounts())
        assertTrue(legacy.exists())

        val second = createSystemServices(context)
        assertEquals(mapOf("rule" to 3), second.persistedConfig.networkCaptureRuleMaxCounts())
    }

    /**
     * A2-10: two threads making the first call resolve the store once, and both get a number from it.
     */
    @Test
    fun `two first calls on the deferred ordinal store resolve it once`() {
        val resolved = AtomicInteger()
        val counter = AtomicInteger()
        val store = DeferredOrdinalStore(
            lazy {
                resolved.incrementAndGet()
                Thread.sleep(50)
                object : OrdinalStore {
                    override fun incrementAndGet(ordinal: Ordinal, scope: String?, seed: () -> Int): Int =
                        counter.incrementAndGet()
                }
            },
        )
        val start = CountDownLatch(1)
        val results = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val threads = (0 until 2).map {
            thread {
                start.await(5, TimeUnit.SECONDS)
                results.add(store.incrementAndGet(Ordinal.Session))
            }
        }
        start.countDown()
        threads.forEach { it.join(5_000) }

        assertEquals(1, resolved.get())
        assertEquals(setOf(1, 2), results.toSet())
    }

    private fun ConfigLoadServices.awaitMigrationMarker() {
        persistedSdkStateStore.value.snapshot()
        val ordinals = sdkStorage.path(SdkDir.InstallState) / SdkStorageLayout.ORDINALS_FILE_NAME
        waitUntilConditionMet(
            waitTimeMs = 5_000,
            dataProvider = { sdkStorage.fileSystem.exists(ordinals) },
            condition = { it },
        )
    }

    private fun createSystemServices(context: FilesDirApplication) = ConfigLoadServices(
        context = context,
        preStartServices = PreStartServices(errorHandler = FakeErrorHandler()),
        instrumentedConfig = FakeInstrumentedConfig(),
        workerThreadPoolSupplier = { FakeWorkerThreadPool(testWorkers = listOf(Worker.Background.PersistenceWorker)) },
        configServiceSupplier = { _, _, _, _, _, _ -> FakeConfigService() },
        fileSystem = FileSystem.SYSTEM,
    ).also { it.awaitMigrationMarker() }
}
