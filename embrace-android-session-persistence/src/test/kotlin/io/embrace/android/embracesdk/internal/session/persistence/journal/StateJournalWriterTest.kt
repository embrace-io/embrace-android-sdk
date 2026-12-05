package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class StateJournalWriterTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var partDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var executor: BlockingScheduledExecutorService
    private var stops = 0
    private val settlements = mutableListOf<Boolean>()

    private val directory = SessionPartDirectory(
        timestamp = 1_700_000_000_000L,
        uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
        userSessionId = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        sessionPartId = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
    )

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        partDir = File(sessionsDir, directory.dirName).apply { mkdirs() }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        executor = BlockingScheduledExecutorService(blockingMode = false)
        stops = 0
        settlements.clear()
    }

    @Test
    fun `every record handed over reads back in order`() {
        val writer = writer()
        writer.offer(opening(), settle())
        writer.offer(change(seq = 2, name = "network", text = "wifi"), settle())
        writer.offer(JournalRecord.Limit("network", 100, 3, 1_000), settle())
        writer.offer(change(seq = 4, name = "screen-automatic", text = "Home"), settle())
        writer.offer(close(lastSeq = 4), settle())

        val journal = readable()
        assertEquals("process-1", journal.opening.processIdentifier)
        assertEquals(listOf(2L, 4L), journal.changes.map { it.seq })
        assertEquals(StateValue("Home", false), journal.changes[1].value)
        assertEquals(mapOf("smoothness.dropped_frames" to "3"), journal.changes[1].attributes)
        assertEquals(listOf(3L), journal.limits.map { it.refusedSeq })
        assertEquals(4L, journal.close?.lastSeq)
        assertFalse(journal.showsStopped)
        assertEquals(List(5) { true }, settlements)
        assertEquals(0, stops)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `appending leaves the existing file prefix byte-identical`() {
        val writer = writer()
        writer.offer(opening(), null)
        val sizes = mutableListOf(journalFile().length())
        var previous = journalFile().readBytes()
        for (seq in 1L..1000L) {
            writer.offer(change(seq = seq, name = "network", text = "wifi"), null)
            val bytes = journalFile().readBytes()
            assertArrayEquals(previous, bytes.copyOf(previous.size))
            previous = bytes
            sizes.add(bytes.size.toLong())
        }
        val first = sizes[1] - sizes[0]
        val thousandth = sizes[1000] - sizes[999]
        // the thousandth change's number takes two varint bytes where the first's takes one, and nothing else differs
        assertEquals(1L, thousandth - first)
    }

    @Test
    fun `the thread that hands records over makes no file call`() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val fileThreads = ConcurrentLinkedQueue<Thread>()
        val writer = StateJournalWriter(
            target = target(),
            directory = directory,
            worker = BackgroundWorker(worker),
            errorHandler = errorHandler,
            onStopped = { stops++ },
            openFile = { file ->
                fileThreads.add(Thread.currentThread())
                ThreadRecordingJournalFile(FileJournalFile(file), fileThreads)
            },
        )
        writer.offer(opening(), null)
        for (seq in 2L..11L) {
            writer.offer(change(seq = seq, name = "network", text = "value-$seq"), null)
        }
        writer.offer(close(lastSeq = 11), null)
        worker.shutdown()
        assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))

        assertEquals(10, readable().changes.size)
        assertTrue(fileThreads.size > 1)
        assertTrue(fileThreads.none { it == Thread.currentThread() })
    }

    @Test
    fun `an oversized record halts the journal and writes a stop record`() {
        val writer = writer(maxRecordBytes = 200)
        writer.offer(opening(), settle())
        writer.offer(change(seq = 2, name = "network", text = "x".repeat(300)), settle())
        writer.offer(change(seq = 3, name = "network", text = "wifi"), settle())

        val journal = readable()
        assertTrue(journal.showsStopped)
        assertTrue(journal.changes.isEmpty())
        assertEquals(listOf(true, false, false), settlements)
        assertEquals(1, stops)
        assertTrue(writer.stopped)
    }

    @Test
    fun `the file size cap reserves space for the stop record`() {
        val maxBytes = 300L
        val writer = writer(maxBytes = maxBytes)
        writer.offer(opening(), null)
        var seq = 1L
        while (!writer.stopped) {
            writer.offer(change(seq = seq++, name = "network", text = "wifi"), null)
        }
        writer.offer(change(seq = seq, name = "network", text = "wifi"), null)
        assertTrue(journalFile().length() <= maxBytes)
        val journal = readable()
        assertTrue(journal.showsStopped)
        assertEquals(1, stops)
    }

    @Test
    fun `partial write failure truncates to the last good byte and appends a stop record`() {
        val writer = writer(failOnAppend = 3, partial = true)
        writer.offer(opening(), settle())
        writer.offer(change(seq = 2, name = "network", text = "wifi"), settle())
        writer.offer(change(seq = 3, name = "network", text = "none"), settle())
        writer.offer(change(seq = 4, name = "network", text = "wifi"), settle())

        val journal = readable()
        assertEquals(listOf(2L), journal.changes.map { it.seq })
        assertTrue(journal.showsStopped)
        assertEquals(listOf(true, true, false, false), settlements)
        assertEquals(1, stops)
        assertEquals(listOf(SdkErrorType.StateJournalWriteFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `an oversized opening record leaves the file empty and the journal inactive`() {
        val writer = writer(maxRecordBytes = 50)
        writer.offer(opening(values = List(10) { JournalRecord.NamedValue("state-$it", StateValue("value", false)) }), settle())
        writer.offer(change(seq = 2, name = "network", text = "wifi"), settle())
        assertFalse(journalFile().exists())
        assertEquals(listOf(false, false), settlements)
        assertEquals(1, stops)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a failed opening write truncates to zero bytes without a stop record`() {
        val writer = writer(failOnAppend = 1, partial = true)
        writer.offer(opening(), settle())
        assertEquals(0L, journalFile().length())
        assertEquals(JournalReadOutcome.Absent, read())
        assertEquals(1, stops)
        assertEquals(listOf(false), settlements)
    }

    @Test
    fun `a part whose folder is missing stops its journal and reports no error of its own`() {
        partDir.deleteRecursively()
        val writer = writer()
        writer.offer(opening(), settle())
        assertEquals(1, stops)
        assertEquals(listOf(false), settlements)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a record that cannot be handed to a worker that throws stops the journal with nothing thrown`() {
        val writer = writer()
        writer.offer(opening(), null)
        executor.shutdown()
        assertFalse(writer.offer(change(seq = 2, name = "network", text = "wifi"), settle()))
        assertTrue(writer.stopped)
        assertEquals(1, stops)
        assertEquals(listOf(false), settlements)
        assertFalse(writer.offer(change(seq = 3, name = "network", text = "none"), settle()))
        assertEquals(1, stops)
        // without room for a stop record the file is indistinguishable from a killed write
        val journal = readable()
        assertFalse(journal.showsStopped)
        assertNull(journal.close)
    }

    @Test
    fun `a record that cannot be handed to a shut down worker stops the journal`() {
        // the SDK's own pools hand back a task already cancelled once they are shut down, and throw nothing
        val pool = ScheduledThreadPoolExecutor(1) { runnable, _ -> (runnable as? Future<*>)?.cancel(false) }
        val writer = StateJournalWriter(target(), directory, BackgroundWorker(pool), errorHandler, { stops++ })
        pool.shutdown()
        assertFalse(writer.offer(opening(), settle()))
        assertTrue(writer.stopped)
        assertEquals(1, stops)
        assertEquals(listOf(false), settlements)
    }

    @Test
    fun `a stop is reported once however many records follow it`() {
        val writer = writer(maxRecordBytes = 200)
        writer.offer(opening(), null)
        repeat(3) { writer.offer(change(seq = 2L + it, name = "network", text = "x".repeat(300)), null) }
        assertEquals(1, stops)
    }

    private fun writer(
        maxBytes: Long = 12L * 1024 * 1024,
        maxRecordBytes: Long = 1024L * 1024,
        failOnAppend: Int = 0,
        partial: Boolean = false,
    ): StateJournalWriter = StateJournalWriter(
        target = target(),
        directory = directory,
        worker = BackgroundWorker(executor),
        errorHandler = errorHandler,
        onStopped = { stops++ },
        openFile = { file -> FailingJournalFile(FileJournalFile(file), failOnAppend, partial, file) },
        maxBytes = maxBytes,
        maxRecordBytes = maxRecordBytes,
    )

    private fun target() = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { directory }

    private fun settle() = JournalSettlement { settlements.add(it) }

    private fun journalFile() = File(partDir, STATE_JOURNAL_FILE_NAME)

    private fun read() = StateJournalReader(errorHandler).read(journalFile())

    private fun readable(): ReadJournal = (read() as JournalReadOutcome.Readable).journal

    private fun opening(values: List<JournalRecord.NamedValue> = defaultValues) =
        JournalRecord.Opening("process-1", 1, 1_000, values, emptyList())

    private val defaultValues = listOf(JournalRecord.NamedValue("network", StateValue("unknown", false)))

    private fun change(seq: Long, name: String, text: String) = JournalRecord.Change(
        seq = seq,
        timestampMs = 1_000 + seq,
        name = name,
        value = StateValue(text, false),
        attributes = if (name == "screen-automatic") mapOf("smoothness.dropped_frames" to "3") else emptyMap(),
    )

    private fun close(lastSeq: Long) = JournalRecord.Close(lastSeq, 0, emptyList(), null)

    /**
     * Appends through a real file, failing the [failOn]th append, after writing half of it where [partial].
     */
    private class ThreadRecordingJournalFile(
        private val delegate: JournalFile,
        private val threads: MutableCollection<Thread>,
    ) : JournalFile by delegate {

        override fun append(bytes: ByteArray) {
            threads.add(Thread.currentThread())
            delegate.append(bytes)
        }

        override fun truncate(size: Long) {
            threads.add(Thread.currentThread())
            delegate.truncate(size)
        }
    }

    private class FailingJournalFile(
        private val delegate: JournalFile,
        private val failOn: Int,
        private val partial: Boolean,
        private val file: File,
    ) : JournalFile by delegate {
        private var appends = 0

        override fun append(bytes: ByteArray) {
            appends++
            if (appends == failOn) {
                if (partial) {
                    file.appendBytes(bytes.copyOf(bytes.size / 2))
                }
                throw IOException("Injected write failure")
            }
            delegate.append(bytes)
        }
    }
}
