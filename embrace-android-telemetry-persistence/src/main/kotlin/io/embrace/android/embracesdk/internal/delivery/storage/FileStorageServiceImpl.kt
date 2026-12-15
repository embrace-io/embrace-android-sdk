package io.embrace.android.embracesdk.internal.delivery.storage

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.traceSection
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.CountingOutputStream
import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.RejectedExecutionException

class FileStorageServiceImpl(
    outputDir: Lazy<File>,
    private val worker: PriorityWorker<StoredTelemetryMetadata>,
    private val errorHandler: ErrorHandler,
    clock: Clock,
    storageLimit: Int = 500,
    maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val counters: FileWriteCounters = sharedCounters,
) : FileStorageService {

    private companion object {
        const val DEFAULT_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1_000L
        val sharedCounters = FileWriteCounters("sf-bytes-written", "sf-files-written")
    }

    private val index = StoredEntryIndex(
        outputDir = outputDir,
        layout = StoredTelemetryMetadataLayout,
        clock = clock,
        errorHandler = errorHandler,
        errorType = SdkErrorType.PayloadStorageFail,
        storageLimit = storageLimit,
        maxAgeMs = maxAgeMs,
    )

    override fun store(metadata: StoredTelemetryMetadata, action: SerializationAction): StorageOutcome {
        // If building the payload or writing it fails, a file system in trouble, such as a full disk, is
        // not expected to recover soon, so this is not worth retrying.
        return errorHandler.guardSdkCode(SdkErrorType.PayloadStorageFail, StorageOutcome.Failed) {
            storeImpl(metadata, action)
        }
    }

    private fun storeImpl(
        metadata: StoredTelemetryMetadata,
        action: SerializationAction,
    ): StorageOutcome = SystemTrace.trace(metadata.traceSection("payload-file-write")) {
        // A pruned entry may not be pruned in the next attempt once delivery frees up capacity
        if (index.prune(newEntry = metadata)) {
            return@trace StorageOutcome.Rejected
        }

        // write to a temporary file then rename it, to avoid sending incomplete files
        // to the backend (i.e. where the process terminates or there isn't any disk space).
        // create temp file inside the payload dir so any orphans are co-located with payloads and
        // swept on next startup, and name it after the payload so an orphan is overwritten by the
        // next attempt rather than duplicated
        val tmpFile = File(index.rootDir, "${metadata.filename}.tmp")
        try {
            val stream = CountingOutputStream(tmpFile.outputStream().buffered())
            stream.use { action(it) }

            // move the complete file to its final location.
            val dst = index.fileFor(metadata)
            dst.parentFile?.mkdirs()
            if (tmpFile.renameTo(dst)) {
                index.add(metadata)
                counters.recordWrite(stream.written)
                StorageOutcome.Stored
            } else {
                // a failed rename is the file system failing, like any other write error
                StorageOutcome.Failed
            }
        } catch (_: InterruptedIOException) {
            Thread.currentThread().interrupt()
            StorageOutcome.Failed
        } catch (_: IOException) {
            StorageOutcome.Failed
        } finally {
            // clean up the temp file on any failure
            tmpFile.delete()
        }
    }

    override fun delete(metadata: StoredTelemetryMetadata, callback: () -> Unit) {
        val action = {
            index.delete(metadata)
            callback()
        }
        // delete the given payload synchronously if the worker is shut down or the job is cancelled
        val submitted = try {
            worker.submit(metadata, action)
        } catch (_: RejectedExecutionException) {
            null
        }
        if (submitted == null || submitted.isCancelled) {
            action()
        }
    }

    override fun loadPayloadAsStream(metadata: StoredTelemetryMetadata): InputStream? {
        return errorHandler.guardSdkCode(SdkErrorType.PayloadStorageFail, null) {
            try {
                index.fileFor(metadata).inputStream().buffered()
            } catch (_: FileNotFoundException) {
                null
            }
        }
    }

    override fun payloadSizeBytes(metadata: StoredTelemetryMetadata): Long? =
        errorHandler.guardSdkCode(SdkErrorType.PayloadStorageFail, null) { index.fileFor(metadata).length() }

    override fun getStoredPayloads(): List<StoredTelemetryMetadata> = index.storedEntries()
}

/**
 * Layout for telemetry payloads, which occupy one file per payload with the metadata encoded in the
 * filename.
 */
internal object StoredTelemetryMetadataLayout : StoredEntryLayout<StoredTelemetryMetadata> {

    override fun fromName(name: String): StoredTelemetryMetadata? =
        StoredTelemetryMetadata.fromFilename(name).getOrNull()

    override fun fileFor(rootDir: File, entry: StoredTelemetryMetadata): File =
        File(rootDir, entry.filename)

    override fun delete(file: File) {
        file.delete()
    }

    override fun timestampOf(entry: StoredTelemetryMetadata): Long = entry.timestamp

    override fun pruneSection(entry: StoredTelemetryMetadata?): String =
        entry?.traceSection("storage-index-prune") ?: "storage-index-prune"

    override val removalComparator: Comparator<StoredTelemetryMetadata> =
        compareByDescending(StoredTelemetryMetadata::envelopeType)
            .thenBy(StoredTelemetryMetadata::timestamp)
}
