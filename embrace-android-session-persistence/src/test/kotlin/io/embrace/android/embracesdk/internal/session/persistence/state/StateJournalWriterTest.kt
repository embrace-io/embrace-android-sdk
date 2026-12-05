package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalProto
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class StateJournalWriterTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var partDir: File
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler

    @Before
    fun setUp() {
        partDir = folder.newFolder("part")
        telemetry = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
    }

    @Test
    fun `records are appended in the order they were handed over behind the version`() {
        val writer = writer()
        val settled = ArrayList<Boolean>()
        writer.append(opening(sequence = 4, values = mapOf("network" to value("wifi")))) { settled.add(it) }
        writer.append(change(5, text = "none")) { settled.add(it) }
        writer.append(close(lastSequence = 5), null)
        writer.close()

        val journal = StateJournalProto.ADAPTER.decode(journalFile(partDir).readBytes())
        assertEquals(1, journal.format_version)
        assertEquals(3, journal.records.size)
        assertEquals(4L, journal.records[0].opening?.sequence)
        assertEquals("none", journal.records[1].change?.text)
        assertEquals(5L, journal.records[2].close?.last_sequence)
        assertEquals(listOf(true, true), settled)
        assertTrue(stops().isEmpty())
    }

    @Test
    fun `a change appends a single record whose size does not grow with what came before`() {
        val writer = writer()
        writer.append(opening(), null)
        val file = journalFile(partDir)
        val sizes = ArrayList<Long>()
        var before = file.readBytes()
        for (sequence in 1L..1000L) {
            writer.append(change(sequence, text = "wifi", timestampMs = JOURNAL_PART_START_MS), null)
            val after = file.readBytes()
            assertArrayEquals(before, after.copyOf(before.size))
            sizes.add((after.size - before.size).toLong())
            before = after
        }

        // the number 1000 takes one byte more than the number 1 as a varint
        assertEquals(sizes.first() + 1, sizes.last())
        assertEquals(sizes[127], sizes[126] + 1)
        assertEquals(sizes[128], sizes[999])
    }

    @Test
    fun `nothing is written and nothing is settled until the worker runs`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val writer = writer(worker = BackgroundWorker(executor))
        var settled: Boolean? = null

        assertTrue(writer.append(opening(), null))
        assertTrue(writer.append(change(1)) { settled = it })

        assertFalse(journalFile(partDir).exists())
        assertNull(settled)

        executor.runCurrentlyBlocked()
        assertEquals(true, settled)
        assertEquals(2, read().records.size)
        assertEquals(1, executor.submitCount)
    }

    @Test
    fun `a record that is too large stops the journal and every later record is refused`() {
        val writer = writer(maxRecordBytes = 200)
        val settled = ArrayList<Boolean>()
        writer.append(opening(), null)
        writer.append(change(1), null)
        writer.append(change(2, text = "x".repeat(300))) { settled.add(it) }
        writer.append(change(3)) { settled.add(it) }
        writer.append(close(lastSequence = 3)) { settled.add(it) }

        val records = read().records
        assertEquals(3, records.size)
        assertEquals(1L, records[1].change?.sequence)
        assertNotNull(records[2].stop)
        assertEquals(listOf(false, false, false), settled)
        assertTrue(writer.stopped)
        assertEquals(1, stops().size)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `an oversized opening record leaves no file content and the journal stays unstarted`() {
        val writer = writer(maxRecordBytes = 200)
        var settled: Boolean? = null
        writer.append(opening(values = mapOf("screen" to value("x".repeat(300))))) { settled = it }
        writer.append(change(1), null)

        assertEquals(0L, journalFile(partDir).length())
        assertEquals(false, settled)
        assertEquals(1, stops().size)
    }

    @Test
    fun `a record that would push the file over its size limit stops the journal with room kept for the stop record`() {
        val openingSize = StateJournalWriter.VERSION_HEADER.size + opening().toFrame().size
        val changeSize = change(1).toFrame().size
        val stopSize = StateJournalWriter.STOP_FRAME.size
        val writer = writer(maxBytes = (openingSize + 2 * changeSize + stopSize).toLong())
        writer.append(opening(), null)
        writer.append(change(1), null)
        writer.append(change(2), null)
        writer.append(change(3), null)
        writer.append(change(4), null)

        val records = read().records
        assertEquals(listOf(1L, 2L), records.mapNotNull { it.change?.sequence })
        assertNotNull(records.last().stop)
        assertEquals((openingSize + 2 * changeSize + stopSize).toLong(), journalFile(partDir).length())
        assertEquals(1, stops().size)
    }

    @Test
    fun `a write that fails midway is truncated away to the last complete record and a stop record follows`() {
        val file = FakeStateJournalFile(journalFile(partDir))
        val writer = writer(fileSource = { file })
        writer.append(opening(), null)
        writer.append(change(1), null)
        file.failNextAppendAfter = 3
        var settled: Boolean? = null
        writer.append(change(2)) { settled = it }
        writer.append(change(3), null)

        val records = read().records
        assertEquals(listOf(1L), records.mapNotNull { it.change?.sequence })
        assertNotNull(records.last().stop)
        assertEquals(false, settled)
        assertEquals(1, stops().size)
        assertEquals(listOf(SdkErrorType.StateJournalWriteFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `if writing the opening fails the file is truncated to zero bytes and no stop is appended`() {
        val file = FakeStateJournalFile(journalFile(partDir))
        val writer = writer(fileSource = { file })
        file.failNextAppendAfter = 4
        writer.append(opening(values = mapOf("network" to value("wifi"))), null)
        writer.append(change(1), null)

        assertEquals(0L, journalFile(partDir).length())
        assertEquals(1, stops().size)
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `when both the append and the truncation after it fail no stop is appended`() {
        val file = FakeStateJournalFile(journalFile(partDir))
        val writer = writer(fileSource = { file })
        writer.append(opening(), null)
        writer.append(change(1), null)
        val wholeBytes = journalFile(partDir).length()
        file.failNextAppendAfter = 3
        file.failCuts = true
        writer.append(change(2), null)

        assertEquals(wholeBytes + 3, journalFile(partDir).length())
        assertEquals(1, stops().size)
    }

    @Test
    fun `a stop is counted exactly once even when appending the stop record fails too`() {
        val file = FakeStateJournalFile(journalFile(partDir))
        val writer = writer(fileSource = { file })
        writer.append(opening(), null)
        writer.append(change(1), null)
        val wholeBytes = journalFile(partDir).length()
        file.failAppends = true
        writer.append(change(2), null)
        writer.append(change(3), null)

        assertEquals(wholeBytes, journalFile(partDir).length())
        assertTrue(writer.stopped)
        assertEquals(1, stops().size)
    }

    @Test
    fun `a part whose folder is not on the device stops the journal once and tracks no error of its own`() {
        val writer = writer(fileSource = { null })
        var settled: Boolean? = null
        writer.append(opening()) { settled = it }
        writer.append(change(1), null)

        assertEquals(false, settled)
        assertEquals(1, stops().size)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a worker that throws fails the hand-over without throwing and the journal is stopped`() {
        val executor = ScheduledThreadPoolExecutor(1).apply { shutdown() }
        val writer = writer(worker = BackgroundWorker(executor))
        var settled: Boolean? = null

        val handedOver = writer.append(opening()) { settled = it }

        assertFalse(handedOver)
        assertTrue(writer.stopped)
        assertEquals(false, settled)
        assertFalse(journalFile(partDir).exists())
        // counted by whoever handed the record over, which is told that the hand-over failed
        assertTrue(stops().isEmpty())
    }

    @Test
    fun `a cancelled future returned by the executor is treated as a failed submit`() {
        val executor =
            ScheduledThreadPoolExecutor(1) { task, _ -> (task as? Future<*>)?.cancel(false) }
        executor.shutdown()
        val writer = writer(worker = BackgroundWorker(executor))

        assertFalse(writer.append(opening(), null))
        assertTrue(writer.stopped)
        assertTrue(writer.append(change(1), null))
        assertFalse(journalFile(partDir).exists())
    }

    @Test
    fun `records handed over from many threads to a real worker are written whole and in order`() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val writer = writer(worker = BackgroundWorker(executor))
        writer.append(opening(), null)
        val lock = Any()
        var next = 0L
        val threads = (1..8).map {
            Thread {
                repeat(250) {
                    // numbers are given and handed over under one lock, as the recorder does
                    synchronized(lock) {
                        next++
                        writer.append(change(next), null)
                    }
                }
            }.apply { start() }
        }
        threads.forEach(Thread::join)
        executor.shutdown()
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))

        assertEquals((1L..2000L).toList(), read().records.mapNotNull { it.change?.sequence })
    }

    private fun writer(
        worker: BackgroundWorker = BackgroundWorker(BlockingScheduledExecutorService(blockingMode = false)),
        maxBytes: Long = 12L * 1024 * 1024,
        maxRecordBytes: Long = 1024L * 1024,
        fileSource: (() -> StateJournalFile?)? = null,
    ): StateJournalWriter = if (fileSource == null) {
        journalWriter(partDir, telemetry, errorHandler, worker, maxBytes, maxRecordBytes)
    } else {
        journalWriter(partDir, telemetry, errorHandler, worker, maxBytes, maxRecordBytes, fileSource)
    }

    private fun read(): StateJournalProto = StateJournalProto.ADAPTER.decode(journalFile(partDir).readBytes())

    private fun stops() = telemetry.appliedLimits.filter { it.first == StateCount.JOURNAL_STOPPED.telemetryName }
}
