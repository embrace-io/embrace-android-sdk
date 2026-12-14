package io.embrace.android.embracesdk.internal.storage

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.semconv.EmbTelemetryAttributes
import okio.Path
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

internal class StorageTelemetryTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val dataDir = "/data".toPath()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val telemetryService = FakeInternalTelemetryService()

    @Test
    fun `counts nested telemetry and ignores files outside the sdk dirs`() {
        val storage = createSdkStorage(fsRule.fileSystem, dataDir / "no_backup", errorHandler)
        write(storage.dir(SdkDir.RemoteConfig) / "config", 3)
        write(storage.dir(SdkDir.InstallState) / "crash_marker", 5)
        write(storage.dir(SdkDir.TelemetryReady) / "payload", 7)
        write(storage.dir(SdkDir.TelemetryPendingSessionParts) / "part" / "spans" / "span", 11)
        write(storage.dir(SdkDir.TelemetryLogEnvelopes) / "envelope", 13)
        write(storage.root / "layout_version", 100)
        write(dataDir / "no_backup" / "app_file", 1000)
        write(dataDir / "cache" / "app_cache", 10000)

        logTelemetry(storage)

        assertEquals(39L, storageUsed())
        assertEquals(1000L, storageAvailable())
    }

    @Test
    fun `reports zero when no dir exists`() {
        val storage = SdkStorageImpl(fsRule.fileSystem, dataDir / "missing", errorHandler)
        logTelemetry(storage)
        assertEquals(0L, storageUsed())
    }

    @Test
    fun `reports bytes used without available bytes when the available bytes cannot be read`() {
        val storage = SdkStorageImpl(fsRule.fileSystem, dataDir / "missing", errorHandler)
        val throwingChecker = object : StorageAvailabilityChecker {
            override fun getAvailableBytes(): Long = throw IllegalArgumentException("Invalid path: /data/missing")
        }
        logTelemetry(storage, throwingChecker)
        assertEquals(0L, storageUsed())
        assertFalse(telemetryService.storageTelemetryMap.containsKey(EmbTelemetryAttributes.EMB_STORAGE_AVAILABLE))
        assertEquals(SdkErrorType.StorageAvailabilityFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    private fun logTelemetry(
        storage: SdkStorage,
        storageAvailabilityChecker: StorageAvailabilityChecker = FakeStorageAvailabilityChecker(),
    ) {
        StorageTelemetry(storage, telemetryService, storageAvailabilityChecker, errorHandler).log()
    }

    private fun storageUsed(): Long? =
        telemetryService.storageTelemetryMap[EmbTelemetryAttributes.EMB_STORAGE_USED]?.toLong()

    private fun storageAvailable(): Long? =
        telemetryService.storageTelemetryMap[EmbTelemetryAttributes.EMB_STORAGE_AVAILABLE]?.toLong()

    private fun write(path: Path, bytes: Int) {
        val fs = fsRule.fileSystem
        path.parent?.let(fs::createDirectories)
        fs.write(path) { write(ByteArray(bytes)) }
    }
}
