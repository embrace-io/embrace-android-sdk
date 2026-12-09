package io.embrace.android.embracesdk.internal.delivery.storage

import io.embrace.android.embracesdk.concurrency.BlockableExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.storedTelemetryComparator
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream

class PayloadStorageServiceImplTest {

    companion object {
        private const val TIMESTAMP = 1500000000L
        private const val UUID = "uuid"
        private const val PROCESS_ID = "pid"
    }

    private val metadata = StoredTelemetryMetadata(TIMESTAMP, UUID, PROCESS_ID, SupportedEnvelopeType.Session)
    private lateinit var service: PayloadStorageService
    private lateinit var outputDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var worker: PriorityWorker<StoredTelemetryMetadata>
    private lateinit var currentProcessId: String
    private lateinit var clock: FakeClock

    @Before
    fun setUp() {
        outputDir = Files.createTempDirectory("output").toFile()
        outputDir.deleteRecursively()
        worker = PriorityWorker(BlockableExecutorService(false))
        errorHandler = FakeErrorHandler(false)
        currentProcessId = PROCESS_ID
        clock = FakeClock(0L)
        service = PayloadStorageServiceImpl(lazy { outputDir }, worker, { currentProcessId }, errorHandler, clock)
    }

    @Test
    fun `test store and load object`() {
        val fileContents = "test"

        // store file
        service.store(metadata) {
            it.write(fileContents.toByteArray())
        }
        val files = outputDir.listFiles()
        val file = files?.single() ?: error("File not found")

        // verify file content was gzipped by reading the bytes through a GZIPInputStream
        assertEquals(fileContents, GZIPInputStream(file.inputStream()).bufferedReader().readText())

        // verify file content that is loaded is gzipped
        val observed = GZIPInputStream(service.loadPayloadAsStream(metadata)).bufferedReader().readText()
        assertEquals(fileContents, observed)

        // delete file
        service.delete(metadata)
        assertEquals(0, outputDir.listFiles()?.size)
        assertNull(service.loadPayloadAsStream(metadata))
    }

    @Test
    fun `payload size reports the gzipped bytes on disk`() {
        val fileContents = "test".repeat(1000)
        service.store(metadata) {
            it.write(fileContents.toByteArray())
        }
        val file = outputDir.listFiles()?.single() ?: error("File not found")

        val observed = checkNotNull(service.payloadSizeBytes(metadata))
        assertEquals(file.length(), observed)

        // the payload is persisted gzipped, so the size reported is the compressed size
        assertTrue(observed < fileContents.toByteArray().size)
    }

    @Test
    fun `payload size is zero for a non existent file`() {
        assertEquals(0L, service.payloadSizeBytes(metadata))
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `delete non existent file`() {
        service.delete(metadata) // no exception thrown
        assertTrue(checkNotNull(outputDir.listFiles()).isEmpty())
    }

    @Test
    fun `load non existent file`() {
        assertNull(service.loadPayloadAsStream(metadata))
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `exception in serialization action when storing`() {
        service.store(metadata) {
            error("Whoops!")
        }
        assertNotNull(errorHandler.sdkErrorMessages.single().throwable)
    }

    @Test
    fun `test objects pruned past limit`() {
        assertNull(outputDir.listFiles())
        service = PayloadStorageServiceImpl(
            lazy { outputDir },
            worker,
            { currentProcessId },
            errorHandler,
            FakeClock(0L),
            null,
            4,
        )

        // exceed storage limit
        listOf(
            Pair(0L, SupportedEnvelopeType.Crash),
            Pair(0L, SupportedEnvelopeType.Session),
            Pair(0L, SupportedEnvelopeType.Log),
            Pair(0L, SupportedEnvelopeType.Blob),
            Pair(1000L, SupportedEnvelopeType.Crash),
            Pair(1000L, SupportedEnvelopeType.Session),
            Pair(1000L, SupportedEnvelopeType.Log),
            Pair(1000L, SupportedEnvelopeType.Blob),
        ).forEach {
            val metadata = StoredTelemetryMetadata(it.first, UUID, PROCESS_ID, it.second)
            service.store(metadata) { stream ->
                stream.write("test".toByteArray())
            }
        }

        val files = outputDir.listFiles() ?: error("No files found")
        val outputs = files.map { StoredTelemetryMetadata.fromFilename(it.name).getOrThrow() }
            .sortedWith(storedTelemetryComparator)
            .map { Pair(it.timestamp, it.envelopeType) }

        val expected = listOf(
            Pair(0L, SupportedEnvelopeType.Crash),
            Pair(1000L, SupportedEnvelopeType.Crash),
            Pair(0L, SupportedEnvelopeType.Session),
            Pair(1000L, SupportedEnvelopeType.Session),
        )
        assertEquals(expected, outputs)
    }

    @Test
    fun `getUndeliveredPayloads only returns incomplete ones with a different process identifier than the current`() {
        listOf("old_pid" to 100_000L, PROCESS_ID to 200_000L).forEach { appInstance ->
            listOf(true, false).forEach { complete ->
                listOf(
                    SupportedEnvelopeType.Crash,
                    SupportedEnvelopeType.Session,
                    SupportedEnvelopeType.Log,
                    SupportedEnvelopeType.Blob,
                ).forEach { type ->
                    val metadata = StoredTelemetryMetadata(
                        timestamp = appInstance.second,
                        uuid = UUID,
                        processIdentifier = appInstance.first,
                        envelopeType = type,
                        complete = complete,
                    )
                    service.store(metadata) { stream ->
                        stream.write("test".toByteArray())
                    }
                }
            }
        }

        with(service.getUndeliveredPayloads()) {
            assertEquals(4, size)
            assertEquals(0, filter { it.complete }.size)
            assertEquals(0, filter { it.processIdentifier == PROCESS_ID }.size)
            assertNotNull(singleOrNull { it.envelopeType == SupportedEnvelopeType.Crash })
            assertNotNull(singleOrNull { it.envelopeType == SupportedEnvelopeType.Session })
            assertNotNull(singleOrNull { it.envelopeType == SupportedEnvelopeType.Log })
            assertNotNull(singleOrNull { it.envelopeType == SupportedEnvelopeType.Blob })
        }
    }

    @Test
    fun `incomplete payload becomes undelivered when process identifier changes`() {
        service.store(metadata.copy(complete = false)) { stream ->
            stream.write("test".toByteArray())
        }

        assertEquals(0, service.getUndeliveredPayloads().size)
        currentProcessId = "new-pid"
        assertEquals(1, service.getUndeliveredPayloads().size)
    }
}
