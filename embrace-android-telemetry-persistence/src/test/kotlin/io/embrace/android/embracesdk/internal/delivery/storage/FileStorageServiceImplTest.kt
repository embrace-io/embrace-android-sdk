package io.embrace.android.embracesdk.internal.delivery.storage

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.concurrency.runConcurrently
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeClock.Companion.DEFAULT_FAKE_CURRENT_TIME
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class FileStorageServiceImplTest {

    private companion object {
        private const val DUMMY_CONTENT = "my file contents"
        private const val MAX_AGE_MS = 10L
    }

    private lateinit var outputDir: File
    private lateinit var service: FileStorageService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var clock: FakeClock

    @Before
    fun setUp() {
        outputDir = Files.createTempDirectory("temp").toFile().apply {
            mkdirs()
        }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        executor = BlockingScheduledExecutorService()
        clock = FakeClock()
        service = FileStorageServiceImpl(
            lazy { outputDir },
            PriorityWorker(executor),
            errorHandler,
            clock,
            maxAgeMs = MAX_AGE_MS,
        )
    }

    @Test
    fun `load payload stream`() {
        storeDummyFile(fakeSessionStoredTelemetryMetadata)

        val storedPayload = service.getStoredPayloads().single()
        assertEquals(fakeSessionStoredTelemetryMetadata.filename, storedPayload.filename)

        service.loadPayloadAsStream(fakeSessionStoredTelemetryMetadata)?.use {
            assertEquals(DUMMY_CONTENT, it.bufferedReader().readText())
        }

        service.delete(fakeSessionStoredTelemetryMetadata)
        executor.queueCompletionTask()
        assertNull(service.loadPayloadAsStream(fakeSessionStoredTelemetryMetadata))
    }

    @Test
    fun `a delete runs inline once the worker has shut down`() {
        storeDummyFile(fakeSessionStoredTelemetryMetadata)
        // like the SDK's worker pool, the shut-down executor cancels rejected work rather than throwing
        val shutDownExecutor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { runnable, _ ->
            (runnable as? Future<*>)?.cancel(false)
        }.apply { shutdown() }
        val crashedService = FileStorageServiceImpl(
            lazy { outputDir },
            PriorityWorker(shutDownExecutor),
            errorHandler,
            clock,
            maxAgeMs = MAX_AGE_MS,
        )

        crashedService.delete(fakeSessionStoredTelemetryMetadata)
        assertNull(crashedService.loadPayloadAsStream(fakeSessionStoredTelemetryMetadata))
    }

    @Test
    fun `payload size reports the bytes on disk`() {
        storeDummyFile(fakeSessionStoredTelemetryMetadata)
        assertEquals(
            DUMMY_CONTENT.toByteArray().size.toLong(),
            service.payloadSizeBytes(fakeSessionStoredTelemetryMetadata),
        )
    }

    @Test
    fun `payload size is zero for a payload that was never stored`() {
        assertEquals(0L, service.payloadSizeBytes(fakeSessionStoredTelemetryMetadata))
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a storage directory that cannot be listed is tracked`() {
        storeDummyFile(fakeSessionStoredTelemetryMetadata)
        assertTrue(outputDir.setReadable(false))

        try {
            val unlistableService = FileStorageServiceImpl(
                lazy { outputDir },
                PriorityWorker(executor),
                errorHandler,
                clock,
                maxAgeMs = MAX_AGE_MS,
            )
            assertTrue(unlistableService.getStoredPayloads().isEmpty())
        } finally {
            outputDir.setReadable(true)
        }
        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.PayloadStorageFail.toString(), error.msg)
        assertTrue(error.throwable is IOException)
    }

    @Test
    fun `a storage root that is not a directory is left for the write to report`() {
        val notADirectory = File.createTempFile("not-a-dir", null)
        val unusableService = FileStorageServiceImpl(
            lazy { notADirectory },
            PriorityWorker(executor),
            errorHandler,
            clock,
            maxAgeMs = MAX_AGE_MS,
        )
        assertTrue(unusableService.getStoredPayloads().isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `load payload stream no file`() {
        assertNull(service.loadPayloadAsStream(fakeSessionStoredTelemetryMetadata))
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `stale payloads are pruned on the next store call`() {
        clock.setCurrentTime(100L)
        val staleMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "aaaaaaaa-0000-0000-0000-000000000001",
            processIdentifier = "proc1",
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
            payloadType = PayloadType.Session,
        )
        storeDummyFile(staleMetadata)
        assertEquals(1, service.getStoredPayloads().size)

        // payload removed
        clock.setCurrentTime(115L)
        val freshMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "aaaaaaaa-0000-0000-0000-000000000002",
            processIdentifier = "proc1",
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
            payloadType = PayloadType.Session,
        )
        storeDummyFile(freshMetadata)

        val remaining = service.getStoredPayloads().map { it.uuid }
        assertEquals(1, remaining.size)
        assertTrue(freshMetadata.uuid in remaining)
        assertNull(service.loadPayloadAsStream(staleMetadata))
    }

    @Test
    fun `payload at exactly the cutoff boundary is not pruned`() {
        clock.setCurrentTime(100L)
        val borderMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "aaaaaaaa-0000-0000-0000-000000000001",
            processIdentifier = "proc1",
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
            payloadType = PayloadType.Session,
        )
        storeDummyFile(borderMetadata)

        // payload not removed
        clock.setCurrentTime(110L)
        val anotherMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "aaaaaaaa-0000-0000-0000-000000000002",
            processIdentifier = "proc1",
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
            payloadType = PayloadType.Session,
        )
        storeDummyFile(anotherMetadata)

        val remaining = service.getStoredPayloads().map { it.uuid }
        assertEquals(2, remaining.size)
        assertTrue(borderMetadata.uuid in remaining)
        assertTrue(anotherMetadata.uuid in remaining)
    }

    @Test
    fun `storedFiles entry removed even when file already deleted from disk`() {
        storeDummyFile(fakeSessionStoredTelemetryMetadata)
        assertEquals(1, service.getStoredPayloads().size)

        // Delete actual file but out of sight this service
        assertTrue(File(outputDir, fakeSessionStoredTelemetryMetadata.filename).delete())

        // File is gone but storedFiles still has the entry
        assertEquals(1, service.getStoredPayloads().size)

        // service.delete should clean up storedFiles regardless of File.delete() result
        var callbackFired = false
        service.delete(fakeSessionStoredTelemetryMetadata) {
            callbackFired = true
        }
        executor.queueCompletionTask()

        // verify that the payload is gone and the callback is fired even if the actual file delete didn't happen
        assertNoStoredPayloads()
        assertTrue(callbackFired)
    }

    @Test
    fun `temp file is cleaned up and the write reported as failed when the file system fails`() {
        val outcome = service.store(fakeSessionStoredTelemetryMetadata) {
            throw IOException("disk full")
        }

        assertEquals(StorageOutcome.Failed, outcome)
        assertNoTempFile()
        assertNoStoredPayloads()
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `an interrupted write restores the interrupt status`() {
        try {
            val outcome = service.store(fakeSessionStoredTelemetryMetadata) {
                throw InterruptedIOException()
            }

            assertEquals(StorageOutcome.Failed, outcome)
            assertNoTempFile()
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a write that throws while serializing the payload is reported as having failed`() {
        val outcome = service.store(fakeSessionStoredTelemetryMetadata) {
            throw IllegalStateException("unserializable span")
        }

        assertEquals(StorageOutcome.Failed, outcome)
        assertNoTempFile()
        assertNoStoredPayloads()
        assertTrue(errorHandler.sdkErrorMessages.single().throwable is IllegalStateException)
    }

    @Test
    fun `an error thrown while serializing the payload is reported as having failed`() {
        val outcome = service.store(fakeSessionStoredTelemetryMetadata) {
            throw OutOfMemoryError("memory pressure")
        }

        assertEquals(StorageOutcome.Failed, outcome)
        assertNoStoredPayloads()
    }

    @Test
    fun `a failure outside serializing the payload is reported as having failed`() {
        val failing = FileStorageServiceImpl(
            lazy { error("payload directory unavailable") },
            PriorityWorker(executor),
            errorHandler,
            clock,
        )

        val outcome = failing.store(fakeSessionStoredTelemetryMetadata) { it.write(DUMMY_CONTENT.toByteArray()) }

        assertEquals(StorageOutcome.Failed, outcome)
        assertTrue(errorHandler.sdkErrorMessages.single().throwable is IllegalStateException)
    }

    @Test
    fun `a payload that cannot be renamed into place is reported as having failed`() {
        assertNoStoredPayloads()
        File(outputDir, fakeSessionStoredTelemetryMetadata.filename).apply {
            mkdirs()
            File(this, "occupant").writeText("in the way")
        }

        val outcome = service.store(fakeSessionStoredTelemetryMetadata) { it.write(DUMMY_CONTENT.toByteArray()) }

        assertEquals(StorageOutcome.Failed, outcome)
        assertNoTempFile()
        assertNoStoredPayloads()
    }

    @Test
    fun `a success storage operation results in the a payload with the expected name in the output directory`() {
        assertEquals(
            StorageOutcome.Stored,
            service.store(fakeSessionStoredTelemetryMetadata) { it.write(DUMMY_CONTENT.toByteArray()) },
        )
        assertEquals(listOf(fakeSessionStoredTelemetryMetadata.filename), outputDir.list()?.toList())
    }

    @Test
    fun `a stale temp file is reclaimed by the next store of the same payload`() {
        // simulate a temp file left behind by a process killed mid-write
        File(outputDir, "${fakeSessionStoredTelemetryMetadata.filename}.tmp").writeText("torn write")

        storeDummyFile(fakeSessionStoredTelemetryMetadata)

        service.loadPayloadAsStream(fakeSessionStoredTelemetryMetadata)?.use {
            assertEquals(DUMMY_CONTENT, it.bufferedReader().readText())
        }
        assertEquals(
            listOf(fakeSessionStoredTelemetryMetadata.filename),
            outputDir.list()?.toList(),
        )
    }

    @Test
    fun `unparseable files are skipped and kept when building the index`() {
        // simulate a payload written by a format this version can't parse
        val bogus = File(outputDir, "not-a-valid-name").apply { writeText("x") }
        // simulate a pre-9.0 payload with a v1 filename
        val v1Payload = File(outputDir, "p3_1700000000000_uuid_pid_true_session_v1.json").apply { writeText("x") }
        // simulate another process's in-flight temp file
        val inFlightTmp = File(outputDir, "${fakeSessionStoredTelemetryMetadata.filename}.tmp").apply { writeText("x") }

        val freshService = FileStorageServiceImpl(
            lazy { outputDir },
            PriorityWorker(executor),
            errorHandler,
            clock,
            maxAgeMs = MAX_AGE_MS,
        )

        // trigger the lazy index init
        assertEquals(0, freshService.getStoredPayloads().size)
        assertTrue(bogus.exists())
        assertTrue(v1Payload.exists())
        assertTrue(inFlightTmp.exists())
    }

    @Test
    fun `concurrent stores and deletes keep the index in sync with disk`() {
        val threadCount = 8
        val payloadsPerThread = 20
        val deleteExecutor = Executors.newFixedThreadPool(4)
        val concurrentService = FileStorageServiceImpl(
            lazy { outputDir },
            PriorityWorker(deleteExecutor),
            errorHandler,
            clock,
            maxAgeMs = MAX_AGE_MS,
        )
        val payloads = List(threadCount) { threadIndex ->
            List(payloadsPerThread) { payloadIndex ->
                StoredTelemetryMetadata(
                    timestamp = clock.now(),
                    uuid = "aaaaaaaa-0000-0000-${threadIndex.toString().padStart(4, '0')}-" +
                        payloadIndex.toString().padStart(12, '0'),
                    processIdentifier = "proc1",
                    envelopeType = SupportedEnvelopeType.Session,
                    complete = true,
                    payloadType = PayloadType.Session,
                )
            }
        }
        // every odd-indexed payload deletes its even-indexed predecessor once stored
        val deleted = payloads.flatMap { threadPayloads ->
            threadPayloads.filterIndexed { index, _ -> index % 2 == 0 }
        }.toSet()
        val stored = payloads.flatten().toSet()
        val deletesFinished = CountDownLatch(deleted.size)

        try {
            runConcurrently(threadCount) { threadIndex ->
                val threadPayloads = payloads[threadIndex]
                threadPayloads.forEachIndexed { index, metadata ->
                    concurrentService.store(metadata) {
                        it.write(DUMMY_CONTENT.toByteArray())
                    }
                    if (index % 2 == 1) {
                        concurrentService.delete(threadPayloads[index - 1]) {
                            deletesFinished.countDown()
                        }
                    }
                }
            }
            // deletes complete asynchronously on the worker, so wait for them separately
            assertTrue(deletesFinished.await(5, TimeUnit.SECONDS))
        } finally {
            deleteExecutor.shutdownNow()
        }
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())

        val indexedFilenames = concurrentService.getStoredPayloads().map { it.filename }.toSet()
        val filenamesOnDisk = checkNotNull(outputDir.listFiles()).map { it.name }.toSet()
        assertEquals(filenamesOnDisk, indexedFilenames)
        assertEquals((stored - deleted).map { it.filename }.toSet(), indexedFilenames)
    }

    @Test
    fun `payloads are pruned by count starting with the lowest priority envelope type`() {
        val limited = createService(storageLimit = 2)
        val crash = metadata("aaaaaaaa-0000-0000-0000-000000000001", SupportedEnvelopeType.Crash)
        val blob = metadata("aaaaaaaa-0000-0000-0000-000000000002", SupportedEnvelopeType.Blob)
        val session = metadata("aaaaaaaa-0000-0000-0000-000000000003", SupportedEnvelopeType.Session)
        storeDummyFile(crash, limited)
        storeDummyFile(blob, limited)
        storeDummyFile(session, limited)

        assertEquals(setOf(crash.uuid, session.uuid), limited.getStoredPayloads().map { it.uuid }.toSet())
        assertNull(limited.loadPayloadAsStream(blob))
    }

    @Test
    fun `a new payload is not written when it is the one pruned by count`() {
        val limited = createService(storageLimit = 2)
        val crash = metadata("aaaaaaaa-0000-0000-0000-000000000001", SupportedEnvelopeType.Crash)
        val session = metadata("aaaaaaaa-0000-0000-0000-000000000002", SupportedEnvelopeType.Session)
        val blob = metadata("aaaaaaaa-0000-0000-0000-000000000003", SupportedEnvelopeType.Blob)
        storeDummyFile(crash, limited)
        storeDummyFile(session, limited)
        val outcome = limited.store(blob) { it.write(DUMMY_CONTENT.toByteArray()) }

        // the pruned payload was never written, and the caller is told so rather than left to assume it was kept
        assertEquals(StorageOutcome.Rejected, outcome)
        assertEquals(setOf(crash.uuid, session.uuid), limited.getStoredPayloads().map { it.uuid }.toSet())
        assertNull(limited.loadPayloadAsStream(blob))
    }

    private fun createService(storageLimit: Int) = FileStorageServiceImpl(
        lazy { outputDir },
        PriorityWorker(executor),
        errorHandler,
        clock,
        storageLimit = storageLimit,
        maxAgeMs = MAX_AGE_MS,
    )

    private fun metadata(uuid: String, envelopeType: SupportedEnvelopeType) = StoredTelemetryMetadata(
        timestamp = clock.now(),
        uuid = uuid,
        processIdentifier = "proc1",
        envelopeType = envelopeType,
        complete = true,
        payloadType = PayloadType.Session,
    )

    private fun storeDummyFile(metadata: StoredTelemetryMetadata, service: FileStorageService) {
        service.store(metadata) {
            it.write(DUMMY_CONTENT.toByteArray())
        }
    }

    private fun storeDummyFile(metadata: StoredTelemetryMetadata) {
        service.store(metadata) {
            it.write(DUMMY_CONTENT.toByteArray())
        }
    }

    private fun assertNoStoredPayloads() {
        assertEquals(0, service.getStoredPayloads().size)
    }

    private fun assertNoTempFile() {
        assertTrue(outputDir.listFiles()?.none { it.name.endsWith(".tmp") } ?: true)
    }

    val fakeSessionStoredTelemetryMetadata = StoredTelemetryMetadata(
        timestamp = DEFAULT_FAKE_CURRENT_TIME + 1000L,
        uuid = "30690ad1-6b87-4e08-b72c-7deca14451d8",
        processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
        envelopeType = SupportedEnvelopeType.Session,
        true,
        payloadType = PayloadType.Session,
    )
}
