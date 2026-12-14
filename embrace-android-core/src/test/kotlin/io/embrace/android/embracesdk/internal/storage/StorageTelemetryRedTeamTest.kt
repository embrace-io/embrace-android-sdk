package io.embrace.android.embracesdk.internal.storage

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.semconv.EmbTelemetryAttributes
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Belongs at:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/storage/StorageTelemetryRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.storage.StorageTelemetryRedTeamTest"
 */
internal class StorageTelemetryRedTeamTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val dataDir = "/data".toPath()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val telemetryService = FakeInternalTelemetryService()

    /**
     * Finding 8 (C1 / A3-5): When sdkStorage.root (noBackupFilesDir/xcor) does not exist, StatFs(dir.value.path)
     * throws IllegalArgumentException. StorageTelemetry.log() does not guard getAvailableBytes(), so log() throws
     * onto IoRegWorker (tracking WorkerTaskFail) and drops emb.storage.used.
     */
    @Test
    fun `a throwing availability checker does not throw out of log or drop emb storage used`() {
        val storage = SdkStorageImpl(fsRule.fileSystem, dataDir / "missing", errorHandler)
        val throwingChecker = object : StorageAvailabilityChecker {
            override fun getAvailableBytes(): Long = throw IllegalArgumentException("Invalid path: /data/missing")
        }

        StorageTelemetry(storage, telemetryService, throwingChecker).log()

        assertEquals("0", telemetryService.storageTelemetryMap[EmbTelemetryAttributes.EMB_STORAGE_USED])
    }
}
