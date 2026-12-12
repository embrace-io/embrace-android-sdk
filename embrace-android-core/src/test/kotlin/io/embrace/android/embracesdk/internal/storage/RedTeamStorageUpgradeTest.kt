package io.embrace.android.embracesdk.internal.storage

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.delivery.storage.FileStorageServiceImpl
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.file.MmapOrdinalStore
import io.embrace.android.embracesdk.internal.storage.migration.LegacyTelemetryMigration
import io.embrace.android.embracesdk.internal.storage.migration.MigrationBudget
import io.embrace.android.embracesdk.internal.storage.migration.MigrationHandle
import io.embrace.android.embracesdk.internal.storage.migration.MigrationWorker
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Belongs at: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/storage/RedTeamStorageUpgradeTest.kt
 * Red-team tests for findings F4, F5, F6, F17, F26 and F35.
 */
internal class RedTeamStorageUpgradeTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val data = "/data".toPath()
    private val filesDir = data / "files"
    private val cacheDir = data / "cache"
    private val noBackup = data / "no_backup"
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val clock = FakeClock()
    private val executor = BlockingScheduledExecutorService(clock)

    private fun migrator(fs: FileSystem) =
        LegacyStorageMigrator(fs, { filesDir }, { cacheDir }, { noBackup }, errorHandler)

    private fun sweeper(fs: FileSystem, storage: SdkStorage, processStartMs: Long, wallMs: Long) = OrphanSweeper(
        storage = storage,
        layoutVersion = SdkStorageLayout.LAYOUT_VERSION,
        processStartMs = processStartMs,
        wallClock = { wallMs },
        errorHandler = errorHandler,
    )

    private fun FileSystem.writeText(path: Path, text: String = "x") {
        createDirectories(checkNotNull(path.parent))
        write(path) { writeUtf8(text) }
    }

    // F4 ---------------------------------------------------------------------------------------------------------

    @Test
    fun `F4 session parts moved after the index loaded are still listed`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        val legacyParts = root / "files" / "embrace_sessions_split"
        val moved = listOf("moved-a", "moved-b").mapIndexed { i, uuid ->
            SessionPartDirectory(timestamp = clock.now() - 10_000L + i, uuid = uuid)
        }
        moved.forEach { fs.writeText(legacyParts / it.dirName / "metadata.pb") }
        val migrator = LegacyStorageMigrator(fs, { root / "files" }, { root / "cache" }, { root / "no_backup" }, errorHandler)
        val storage = createSdkStorage(fs, root / "no_backup", errorHandler)
        val store = SessionPartDirectoryStore(
            storage.lazyFile(SdkDir.TelemetryPendingSessionParts),
            BackgroundWorker(executor),
            clock,
            errorHandler,
        )

        // the telemetry move outlives its budget, so a session part of this launch starts first and loads the index
        val fresh = SessionPartDirectory(timestamp = clock.now(), uuid = "fresh")
        store.create(fresh)
        executor.runCurrentlyBlocked()
        migrator.moveTelemetry()

        val listed = store.storedDirectories().map { it.dirName }.toSet()
        val onDisk = File(storage.path(SdkDir.TelemetryPendingSessionParts).toString()).list().orEmpty().toSet()
        assertEquals("on disk: $onDisk", onDisk, listed)
        assertTrue(listed.containsAll(moved.map { it.dirName }))
    }

    // F5 ---------------------------------------------------------------------------------------------------------

    @Test
    fun `F5 9x config and telemetry are moved when filesDir embrace is absent`() {
        val fs = fsRule.fileSystem
        val payload = "p3_1726739283136_c2610cd1-389f-422a-bfbc-25312c7a599a_pid_true_aei_none_none_v2.json"
        fs.writeText(filesDir / "embrace_remote_config" / "most_recent_response")
        fs.writeText(filesDir / "embrace_payloads" / payload)
        val storage = createSdkStorage(fs, noBackup, errorHandler)
        val worker = MigrationWorker(errorHandler)
        val migration = LegacyTelemetryMigration(worker, migrator(fs), errorHandler, sweeper(fs, storage, 0L, 0L))
        val schedulerExecutor = BlockingScheduledExecutorService(FakeClock())

        migration.move(MigrationBudget(worker, errorHandler, 5_000))
        migration.start()
        migration.sweepOrphans(BackgroundWorker(schedulerExecutor))
        schedulerExecutor.moveForwardAndRunBlocked(LegacyTelemetryMigration.SWEEP_DELAY_MS)
        worker.submit("drain", Unit, SdkErrorType.Ignored) {}.await()

        assertTrue(fs.exists(storage.path(SdkDir.RemoteConfig) / "most_recent_response"))
        assertTrue(fs.exists(storage.path(SdkDir.TelemetryReady) / payload))
    }

    @Test
    fun `F5 telemetry in the cacheDir fallback is moved`() {
        val fs = fsRule.fileSystem
        val payload = "p3_1726739283136_c2610cd1-389f-422a-bfbc-25312c7a599a_pid_true_aei_none_none_v2.json"
        fs.writeText(filesDir / "embrace" / "other")
        fs.writeText(cacheDir / "embrace_payloads" / payload)
        val storage = createSdkStorage(fs, noBackup, errorHandler)

        migrator(fs).moveTelemetry()
        migrator(fs).deleteLegacyInstallState()

        assertTrue(fs.exists(storage.path(SdkDir.TelemetryReady) / payload))
    }

    // F6 ---------------------------------------------------------------------------------------------------------

    @Test
    fun `F6 a payload file with a bad token is not left forever`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        val storage = createSdkStorage(fs, root, errorHandler)
        val bad = storage.dir(SdkDir.TelemetryReady) / "p3_notanumber_uuid_pid_true_aei_none_none_v2.json"
        fs.writeText(bad)
        File(bad.toString()).setLastModified(1_000L)
        val service = FileStorageServiceImpl(
            lazy { storage.dir(SdkDir.TelemetryReady).toFile() },
            PriorityWorker(executor),
            errorHandler,
            clock,
        )
        service.getStoredPayloads()

        sweeper(fs, storage, clock.now(), clock.now() + OrphanSweeper.MIN_STALE_AGE_MS + 1).sweep()

        assertTrue("file still on disk and never read: $bad", !fs.exists(bad))
    }

    @Test
    fun `F6 a session part directory with a bad timestamp is not left forever`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        val storage = createSdkStorage(fs, root, errorHandler)
        val bad = storage.dir(SdkDir.TelemetryPendingSessionParts) / "v1_notanumber_uuid_none_none"
        fs.writeText(bad / "metadata.pb")
        File(bad.toString()).setLastModified(1_000L)
        File((bad / "metadata.pb").toString()).setLastModified(1_000L)
        val store = SessionPartDirectoryStore(
            storage.lazyFile(SdkDir.TelemetryPendingSessionParts),
            BackgroundWorker(executor),
            clock,
            errorHandler,
        )
        store.storedDirectories()

        sweeper(fs, storage, clock.now(), clock.now() + OrphanSweeper.MIN_STALE_AGE_MS + 1).sweep()

        assertTrue("directory still on disk and never read: $bad", !fs.exists(bad))
    }

    // F17 --------------------------------------------------------------------------------------------------------

    private val v1Payload = "p3_1726739283136_c2610cd1-389f-422a-bfbc-25312c7a599a_pid_true_aei_v1.json"

    @Test
    fun `F17 an 8x payload moved by the upgrade is read`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        fs.writeText(root / "files" / "embrace_payloads" / v1Payload)
        LegacyStorageMigrator(fs, { root / "files" }, { root / "cache" }, { root / "no_backup" }, errorHandler).moveTelemetry()
        val storage = createSdkStorage(fs, root / "no_backup", errorHandler)
        val service = FileStorageServiceImpl(
            lazy { storage.dir(SdkDir.TelemetryReady).toFile() },
            PriorityWorker(executor),
            errorHandler,
            clock,
        )

        assertEquals(1, service.getStoredPayloads().size)
    }

    @Test
    fun `F17 an 8x payload moved by the upgrade is not swept`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        fs.writeText(root / "files" / "embrace_payloads" / v1Payload)
        LegacyStorageMigrator(fs, { root / "files" }, { root / "cache" }, { root / "no_backup" }, errorHandler).moveTelemetry()
        val storage = createSdkStorage(fs, root / "no_backup", errorHandler)
        val moved = storage.path(SdkDir.TelemetryReady) / v1Payload
        File(moved.toString()).setLastModified(1_000L)

        sweeper(fs, storage, clock.now(), clock.now() + OrphanSweeper.MIN_STALE_AGE_MS + 1).sweep()

        assertTrue(fs.exists(moved))
    }

    // F26 --------------------------------------------------------------------------------------------------------

    @Test
    fun `F26 a restored user session number of -1 does not stamp every session part -1`() {
        val fs = FileSystem.SYSTEM
        val path = tmp.root.toOkioPath() / "ordinals.bin"
        MmapOrdinalStore.create(fs, path, emptyMap())
        val store = checkNotNull(MmapOrdinalStore.open(File(path.toString()), errorHandler))

        // SessionOrchestratorImpl seeds SessionPart with the restored user session's number, which launch 1 persisted as -1
        val numbers = List(3) { store.incrementAndGet(Ordinal.SessionPart) { -1 } }

        assertTrue("part numbers $numbers", numbers.all { it > 0 } && numbers.toSet().size == 3)
    }

    // F35 --------------------------------------------------------------------------------------------------------

    @Test
    fun `F35 a prefs migration timeout is tracked as PrefsMigrationFail while the telemetry move runs`() {
        val worker = MigrationWorker(errorHandler)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        worker.submit("telemetry-move", Unit, SdkErrorType.StorageMigrationFail) {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // the prefs migration runs on a worker of its own, so its handle is never queued behind the move
        val prefs = MigrationHandle("prefs", false, errorHandler)

        MigrationBudget(worker, errorHandler, 100).await(prefs, SdkErrorType.PrefsMigrationFail)
        release.countDown()

        assertEquals(listOf("PrefsMigrationFail"), errorHandler.sdkErrorMessages.map { it.msg })
    }

    // Controls: the same setups with the one variable the finding blames changed, which must pass ---------------------

    private val v2Payload = "p3_1726739283136_c2610cd1-389f-422a-bfbc-25312c7a599a_pid_true_aei_none_none_v2.json"

    @Test
    fun `control F5 with filesDir embrace present the config and telemetry are moved`() {
        val fs = fsRule.fileSystem
        fs.writeText(filesDir / "embrace" / "other")
        fs.writeText(filesDir / "embrace_remote_config" / "most_recent_response")
        fs.writeText(filesDir / "embrace_payloads" / v2Payload)
        val storage = createSdkStorage(fs, noBackup, errorHandler)
        val worker = MigrationWorker(errorHandler)
        val migration = LegacyTelemetryMigration(worker, migrator(fs), errorHandler, sweeper(fs, storage, 0L, 0L))
        val schedulerExecutor = BlockingScheduledExecutorService(FakeClock())

        migration.move(MigrationBudget(worker, errorHandler, 5_000))
        migration.start()
        migration.sweepOrphans(BackgroundWorker(schedulerExecutor))
        schedulerExecutor.moveForwardAndRunBlocked(LegacyTelemetryMigration.SWEEP_DELAY_MS)
        worker.submit("drain", Unit, SdkErrorType.Ignored) {}.await()

        assertTrue(fs.exists(storage.path(SdkDir.RemoteConfig) / "most_recent_response"))
        assertTrue(fs.exists(storage.path(SdkDir.TelemetryReady) / v2Payload))
    }

    @Test
    fun `control F17 a v2 payload moved by the upgrade is not swept`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        fs.writeText(root / "files" / "embrace_payloads" / v2Payload)
        LegacyStorageMigrator(fs, { root / "files" }, { root / "cache" }, { root / "no_backup" }, errorHandler).moveTelemetry()
        val storage = createSdkStorage(fs, root / "no_backup", errorHandler)
        val moved = storage.path(SdkDir.TelemetryReady) / v2Payload
        File(moved.toString()).setLastModified(1_000L)

        sweeper(fs, storage, clock.now(), clock.now() + OrphanSweeper.MIN_STALE_AGE_MS + 1).sweep()

        assertTrue(fs.exists(moved))
    }

    @Test
    fun `control F6 a well formed v2 payload name parses and is listed`() {
        val fs = FileSystem.SYSTEM
        val storage = createSdkStorage(fs, tmp.root.toOkioPath(), errorHandler)
        fs.writeText(storage.dir(SdkDir.TelemetryReady) / v2Payload)
        val service = FileStorageServiceImpl(
            lazy { storage.dir(SdkDir.TelemetryReady).toFile() },
            PriorityWorker(executor),
            errorHandler,
            clock,
        )

        assertEquals(1, service.getStoredPayloads().size)
    }

    @Test
    fun `control F4 session parts moved before the index loads are listed`() {
        val fs = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        val part = SessionPartDirectory(timestamp = clock.now() - 10_000L, uuid = "moved-a")
        fs.writeText(root / "files" / "embrace_sessions_split" / part.dirName / "metadata.pb")
        LegacyStorageMigrator(fs, { root / "files" }, { root / "cache" }, { root / "no_backup" }, errorHandler).moveTelemetry()
        val storage = createSdkStorage(fs, root / "no_backup", errorHandler)
        val store = SessionPartDirectoryStore(
            storage.lazyFile(SdkDir.TelemetryPendingSessionParts),
            BackgroundWorker(executor),
            clock,
            errorHandler,
        )

        assertEquals(listOf(part.dirName), store.storedDirectories().map { it.dirName })
    }

    @Test
    fun `control F26 a valid seed advances`() {
        val fs = FileSystem.SYSTEM
        val path = tmp.root.toOkioPath() / "ordinals.bin"
        MmapOrdinalStore.create(fs, path, emptyMap())
        val store = checkNotNull(MmapOrdinalStore.open(File(path.toString()), errorHandler))

        assertEquals(listOf(5, 6, 7), List(3) { store.incrementAndGet(Ordinal.SessionPart) { 5 } })
    }

    @Test
    fun `control F35 an idle worker tracks the budget's own error type`() {
        val worker = MigrationWorker(errorHandler)

        MigrationBudget(worker, errorHandler, 100).await(MigrationHandle("prefs", false, errorHandler), SdkErrorType.PrefsMigrationFail)

        assertEquals(listOf("PrefsMigrationFail"), errorHandler.sdkErrorMessages.map { it.msg })
    }
}
