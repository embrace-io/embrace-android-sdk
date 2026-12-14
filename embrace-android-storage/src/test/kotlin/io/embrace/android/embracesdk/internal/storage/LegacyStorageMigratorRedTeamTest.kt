package io.embrace.android.embracesdk.internal.storage

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.store.file.FilePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.Path
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Belongs at:
 * embrace-android-storage/src/test/kotlin/io/embrace/android/embracesdk/internal/storage/LegacyStorageMigratorRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-storage:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.storage.LegacyStorageMigratorRedTeamTest"
 */
internal class LegacyStorageMigratorRedTeamTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val data = "/data".toPath()
    private val filesDir = data / "files"
    private val cacheDir = data / "cache"
    private val noBackupFilesDir = data / "no_backup"
    private val root = noBackupFilesDir / SdkStorageLayout.ROOT_DIR_NAME
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    /**
     * Finding 7 (C1 / F1-30): When 9.5.0 fell back to cacheDir for telemetry (or wrote embrace_payloads without
     * filesDir/embrace existing), hasLegacyTelemetry() returns false, moveTelemetry() does not move cacheDir
     * telemetry, and deleteLegacyInstallState() deletes it without moving it.
     */
    @Test
    fun `telemetry in 9x cacheDir fallback is moved rather than deleted`() {
        val fs = fsRule.fileSystem
        val cachePayload = cacheDir / "embrace_payloads" / "1_1000_uuid_proc_true_log_none_none_v2.json"
        writeText(cachePayload, "cached-payload")

        val migrator = LegacyStorageMigrator(fs, { filesDir }, { cacheDir }, { noBackupFilesDir }, errorHandler)
        assertTrue("hasLegacyTelemetry should detect cacheDir fallback telemetry", migrator.hasLegacyTelemetry())

        migrator.moveTelemetry()
        migrator.deleteLegacyInstallState()

        val target = SdkStorageImpl(fs, root, errorHandler).path(SdkDir.TelemetryReady) / cachePayload.name
        assertTrue("Cache-fallback payload should have been moved into xcor/telemetry/ready", fs.exists(target))
    }

    /**
     * Finding 7b (C1 / F1-29): When filesDir/embrace_payloads exists without filesDir/embrace (e.g. 9.5.0 died
     * before IoRegWorker created filesDir/embrace or install state fell back to cacheDir), hasLegacyTelemetry()
     * returns false and sweepOrphans deletes filesDir/embrace_payloads without moving it.
     */
    @Test
    fun `hasLegacyTelemetry is true when filesDir embrace_payloads exists without filesDir embrace`() {
        val fs = fsRule.fileSystem
        writeText(filesDir / "embrace_payloads" / "1_1000_uuid_proc_true_log_none_none_v2.json", "payload")

        val migrator = LegacyStorageMigrator(fs, { filesDir }, { cacheDir }, { noBackupFilesDir }, errorHandler)
        assertTrue(migrator.hasLegacyTelemetry())
    }

    /**
     * C1 / F1-8: A directory sitting where persisted_sdk_state.bin belongs reads as empty state with a fresh
     * identity and tracks PersistedSdkStateLoadFail.
     */
    @Test
    fun `a directory at persisted_sdk_state bin reads as fresh state and tracks load failure`() {
        val fs = fsRule.fileSystem
        val dirAtStatePath = root / "install_state" / SdkStorageLayout.PERSISTED_SDK_STATE_FILE_NAME
        fs.createDirectories(dirAtStatePath)

        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val store = FilePersistedSdkStateStore(
            fileSystem = fs,
            path = dirAtStatePath,
            worker = BackgroundWorker(executor),
            errorHandler = errorHandler,
            clock = FakeClock(42L),
            uuidSource = TestUuidSource(),
        )
        val snapshot = store.snapshot()
        assertEquals(42L, snapshot.installTimestampMs)
        assertTrue(errorHandler.sdkErrorMessages.any { it.msg == SdkErrorType.PersistedSdkStateLoadFail.toString() })
    }

    private fun writeText(path: Path, text: String) {
        val fs = fsRule.fileSystem
        fs.createDirectories(checkNotNull(path.parent))
        fs.write(path) { writeUtf8(text) }
    }
}
