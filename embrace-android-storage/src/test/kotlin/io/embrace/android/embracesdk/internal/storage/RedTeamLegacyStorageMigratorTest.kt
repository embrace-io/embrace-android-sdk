package io.embrace.android.embracesdk.internal.storage

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Red team, C1 file-backed storage and its migration, case F1-30 (what it replaced): 9.x wrote a telemetry directory
 * under the cache dir when it could not create it under the files dir, and read it back from there on the next
 * launch. The upgrade should move that telemetry as it moves the telemetry in the files dir.
 *
 * Belongs at
 * embrace-android-storage/src/test/kotlin/io/embrace/android/embracesdk/internal/storage/RedTeamLegacyStorageMigratorTest.kt
 *
 * Run: ./gradlew :embrace-android-storage:testReleaseUnitTest --tests "*RedTeamLegacyStorageMigratorTest*"
 */
internal class RedTeamLegacyStorageMigratorTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val data = "/data".toPath()
    private val filesDir = data / "files"
    private val cacheDir = data / "cache"
    private val noBackupFilesDir = data / "no_backup"
    private val root = noBackupFilesDir / SdkStorageLayout.ROOT_DIR_NAME
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Test
    fun `9x telemetry that fell back to the cache dir is moved`() {
        val fs = fsRule.fileSystem
        // 9.x created its install state under the files dir, and fell back to the cache dir for its payloads
        fs.writeText(filesDir / "embrace" / "embrace_crash_marker", "1")
        fs.writeText(cacheDir / "embrace_payloads" / "payload", "pending")
        val migrator = migrator(fs)

        assertTrue(migrator.hasLegacyTelemetry())
        migrator.moveTelemetry()
        migrator.deleteLegacyInstallState()

        val moved = SdkStorageImpl(fs, root, errorHandler).path(SdkDir.TelemetryReady) / "payload"
        assertTrue("the cache dir payload was deleted without being moved", fs.exists(moved))
        assertEquals("pending", fs.read(moved) { readUtf8() })
    }

    /**
     * The same fallback for the install state: 9.x kept its crash marker directly in the cache dir when the files
     * dir's `embrace` directory could not be created, so that directory does not exist and nothing is moved.
     */
    @Test
    fun `9x telemetry is moved when the install state fell back to the cache dir`() {
        val fs = fsRule.fileSystem
        fs.writeText(cacheDir / "embrace_crash_marker", "1")
        fs.writeText(filesDir / "embrace_payloads" / "payload", "pending")
        val migrator = migrator(fs)

        if (migrator.hasLegacyTelemetry()) {
            migrator.moveTelemetry()
        }
        migrator.deleteLegacyInstallState()

        val moved = SdkStorageImpl(fs, root, errorHandler).path(SdkDir.TelemetryReady) / "payload"
        assertTrue("the files dir payload was deleted without being moved", fs.exists(moved))
    }

    private fun migrator(fs: FileSystem) =
        LegacyStorageMigrator(fs, { filesDir }, { cacheDir }, { noBackupFilesDir }, errorHandler)

    private fun FileSystem.writeText(path: Path, text: String) {
        createDirectories(checkNotNull(path.parent))
        write(path) { writeUtf8(text) }
    }
}
