package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.concurrency.BlockableExecutorService
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageService
import io.embrace.android.embracesdk.internal.delivery.storage.SerializationAction
import io.embrace.android.embracesdk.internal.delivery.storage.StorageOutcome
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * [processIdProvider] returns the running process's id. [getUndeliveredPayloads] leaves out incomplete payloads
 * stamped with that id, as the real storage does, so in a test that runs the SDK the provider must return that SDK's
 * process id.
 */
class FakePayloadStorageService(
    private val processIdProvider: () -> String = UUID.randomUUID().toString().let { id -> { id } },
    workerExecutor: BlockableExecutorService? = null,
) : PayloadStorageService {
    private val serializer = TestPlatformSerializer()
    private val cachedPayloads = Collections.synchronizedMap(LinkedHashMap<StoredTelemetryMetadata, ByteArray>())
    private val deletedPayloads = CopyOnWriteArrayList<StoredTelemetryMetadata>()

    private val worker = if (workerExecutor != null) {
        PriorityWorker<StoredTelemetryMetadata>(workerExecutor)
    } else {
        null
    }

    val storeCount = AtomicInteger(0)
    val deleteCount = AtomicInteger(0)

    /**
     * Number of streams returned by [loadPayloadAsStream] that have since been closed.
     * Lets tests verify that callers close the payload stream they were handed.
     */
    val closedStreamCount = AtomicInteger(0)

    /**
     * Throw [IOException] on storage call
     */
    var failStorage: Boolean = false

    /**
     * Reports every store as failed, as when the payload or the file system fails
     */
    var reportFailure: Boolean = false

    /**
     * Rejects every storage call without throwing, as when storage is at capacity
     */
    var rejectStorage: Boolean = false

    override fun store(metadata: StoredTelemetryMetadata, action: SerializationAction): StorageOutcome {
        storeCount.incrementAndGet()
        if (failStorage) {
            throw IOException("Failed to store payload")
        }
        if (rejectStorage) {
            return StorageOutcome.Rejected
        }
        if (reportFailure) {
            return StorageOutcome.Failed
        }

        val baos = ByteArrayOutputStream()
        if (metadata.payloadType != PayloadType.Attachment) {
            action(GZIPOutputStream(baos))
        } else {
            action(baos)
        }
        cachedPayloads[metadata] = baos.toByteArray()
        return StorageOutcome.Stored
    }

    override fun loadPayloadAsStream(metadata: StoredTelemetryMetadata): InputStream? {
        return try {
            cachedPayloads[metadata]?.let { bytes ->
                object : FilterInputStream(ByteArrayInputStream(bytes)) {
                    override fun close() {
                        closedStreamCount.incrementAndGet()
                        super.close()
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun payloadSizeBytes(metadata: StoredTelemetryMetadata): Long? =
        cachedPayloads[metadata]?.size?.toLong() ?: 0L

    override fun delete(metadata: StoredTelemetryMetadata, callback: () -> Unit) {
        if (worker == null) {
            deleteSynchronous(metadata, callback)
        } else {
            worker.submit(metadata) {
                deleteSynchronous(metadata, callback)
            }
        }
    }

    override fun getPayloadsByPriority(): List<StoredTelemetryMetadata> =
        cachedPayloads.filter { it.key.complete }.keys.toList()

    // read through storedPayloadMetadata, which iterates the synchronized map under its lock, since the SDK stores
    // and deletes on its workers while a test reads
    override fun getUndeliveredPayloads(): List<StoredTelemetryMetadata> =
        storedPayloadMetadata().filter { !it.complete && it.processIdentifier != processIdProvider() }

    fun addPayload(metadata: StoredTelemetryMetadata, data: Envelope<*>) {
        store(metadata) { stream ->
            serializer.toJson(data, metadata.envelopeType.requireEnvelopeSerializer(), stream)
        }
    }

    fun addFakePayload(metadata: StoredTelemetryMetadata) {
        createFakePayload(metadata)?.let { addPayload(metadata, it) }
    }

    fun storedFilenames(): List<String> = cachedPayloads.keys.map { it.filename }

    fun storedPayloads(): List<ByteArray> = cachedPayloads.values.toList()

    fun storedPayloadMetadata(): List<StoredTelemetryMetadata> {
        return synchronized(cachedPayloads) { cachedPayloads.keys.toList() }
    }

    /**
     * The payloads deleted so far, in order. A complete payload is deleted once it has been delivered.
     */
    fun deletedPayloadMetadata(): List<StoredTelemetryMetadata> = deletedPayloads.toList()

    fun storedPayloadCount() = cachedPayloads.size

    fun clearStorage() {
        cachedPayloads.clear()
    }

    fun removePayloadSilently(metadata: StoredTelemetryMetadata) {
        cachedPayloads.remove(metadata)
    }

    private fun createFakePayload(metadata: StoredTelemetryMetadata) =
        when (metadata.envelopeType) {
            SupportedEnvelopeType.Session -> Envelope(data = SessionPartPayload())
            SupportedEnvelopeType.Crash,
            SupportedEnvelopeType.Log,
            SupportedEnvelopeType.Blob,
            -> Envelope(data = LogPayload())
            SupportedEnvelopeType.Attachment -> null
        }

    private fun deleteSynchronous(metadata: StoredTelemetryMetadata, callback: () -> Unit) {
        cachedPayloads.remove(metadata)
        deleteCount.getAndIncrement()
        deletedPayloads.add(metadata)
        callback()
    }

    fun getPersistedCrashLog(
        payloadType: PayloadType = PayloadType.JvmCrash,
    ): Envelope<LogPayload> {
        val metadata = storedPayloadMetadata().single {
            it.payloadType == payloadType && it.complete
        }
        return serializer.fromJson(
            GZIPInputStream(loadPayloadAsStream(metadata)),
            Envelope.logEnvelopeSerializer,
        )
    }
}
