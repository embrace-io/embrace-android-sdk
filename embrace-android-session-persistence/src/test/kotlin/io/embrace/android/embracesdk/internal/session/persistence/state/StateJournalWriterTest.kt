package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateAppendListener
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.buffer
import okio.source
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class StateJournalWriterTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var executor: ScheduledThreadPoolExecutor
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var listener: RecordingListener
    private lateinit var target: SessionPartWriteTarget

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        executor = ScheduledThreadPoolExecutor(1) { runnable -> Thread(runnable, WORKER_THREAD_NAME) }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        listener = RecordingListener()
        target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { PART }
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `records round trip in hand over order`() {
        createPartDir()
        val writer = writer()
        val records = listOf(opening(), change(1), limit(2), change(3), close(3))

        records.forEach { assertEquals(HandOverResult.HANDED_OVER, writer.handOver(it)) }
        awaitWorker()

        val contents = readContents()
        assertEquals(listOf(1L, 3L), contents.changes.map { it.seq })
        assertEquals(listOf(2L), contents.limits.map { it.seq })
        assertEquals(3L, contents.close?.lastSeq)
        assertFalse(contents.cutShort)
        assertFalse(contents.showsStop)
        assertEquals(records, listener.appended.map { it.record })
        assertTrue(listener.appended.all { it.thread == WORKER_THREAD_NAME && it.journal === writer })
        assertEquals(0, listener.stopped.get())
        assertTrue(telemetryService.appliedLimits.isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a change with a larger number grows the file by one byte more than the first change and never alters earlier bytes`() {
        createPartDir()
        val writer = writer()
        writer.handOver(opening())
        awaitWorker()

        val beforeFirst = journalFile().length()
        writer.handOver(change(1))
        awaitWorker()
        val firstGrowth = journalFile().length() - beforeFirst

        (2L until LATER_CHANGE_SEQ).forEach { writer.handOver(change(it)) }
        awaitWorker()
        val beforeLater = journalFile().readBytes()
        writer.handOver(change(LATER_CHANGE_SEQ))
        awaitWorker()
        val afterLater = journalFile().readBytes()

        // seq 1 takes one byte as a varint and seq 1,000 two; the time and the frame length keep their widths
        assertEquals(firstGrowth + 1, (afterLater.size - beforeLater.size).toLong())
        assertTrue(afterLater.copyOf(beforeLater.size).contentEquals(beforeLater))
    }

    @Test
    fun `the file starts with the format version`() {
        createPartDir()
        val writer = writer()

        writer.handOver(opening())
        awaitWorker()

        val bytes = journalFile().readBytes()
        val versionFrame = StateJournalFormat.VERSION_FRAME
        assertTrue(bytes.copyOf(versionFrame.size).contentEquals(versionFrame))
    }

    @Test
    fun `records handed over from several threads under one lock reach the file in hand over order`() {
        createPartDir()
        val writer = writer()
        val lock = Any()
        var seq = 0L
        writer.handOver(opening())
        val start = CountDownLatch(1)
        val threads = (1..THREADS).map {
            Thread {
                start.await()
                repeat(CHANGES_PER_THREAD) {
                    synchronized(lock) {
                        seq++
                        writer.handOver(change(seq))
                    }
                }
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join() }
        writer.handOver(close(seq))
        awaitWorker()

        val contents = readContents()
        assertEquals((1L..(THREADS * CHANGES_PER_THREAD).toLong()).toList(), contents.changes.map { it.seq })
        assertFalse(contents.cutShort)
    }

    @Test
    fun `a full file ends with a stop record`() {
        createPartDir()
        val openingBytes = StateJournalFormat.VERSION_FRAME.size + frameSize(opening())
        val maxBytes = openingBytes + 2 * frameSize(change(1)) + StateJournalFormat.STOP_FRAME.size
        val writer = writer(maxBytes = maxBytes.toLong())

        listOf(opening(), change(1), change(2), change(3), change(4)).forEach {
            assertEquals(HandOverResult.HANDED_OVER, writer.handOver(it))
        }
        awaitWorker()

        assertEquals(maxBytes.toLong(), journalFile().length())
        val contents = readContents()
        assertEquals(listOf(1L, 2L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertTrue(contents.cutShort)
        assertEquals(HandOverResult.REFUSED, writer.handOver(change(5)))
        assertStoppedOnce()
    }

    @Test
    fun `an oversized record ends the journal with a stop record`() {
        createPartDir()
        val writer = writer(maxRecordBytes = SMALL_RECORD_LIMIT)

        writer.handOver(opening())
        writer.handOver(change(1))
        writer.handOver(change(2, value = "x".repeat(SMALL_RECORD_LIMIT.toInt())))
        writer.handOver(change(3))
        awaitWorker()

        val contents = readContents()
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertStoppedOnce()
    }

    @Test
    fun `an oversized opening leaves an empty file`() {
        createPartDir()
        val writer = writer(maxRecordBytes = SMALL_RECORD_LIMIT)
        val values = (1..10).map { StateEntry("state$it", "value$it", false) }

        writer.handOver(opening(values))
        writer.handOver(change(1))
        awaitWorker()

        assertEquals(0L, journalFile().length())
        assertSame(StateJournalRead.Absent, read())
        assertTrue(listener.appended.isEmpty())
        assertStoppedOnce()
    }

    @Test
    fun `a partial write is truncated before the stop record`() {
        createPartDir()
        val writer = writer(openFile = { PartlyFailingFile(it, failingAppend = 3) })

        listOf(opening(), change(1), change(2), change(3)).forEach(writer::handOver)
        awaitWorker()

        val contents = readContents()
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertEquals(2, listener.appended.size)
        assertEquals(listOf(SdkErrorType.StateJournalWriteFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
        assertStoppedOnce()
    }

    @Test
    fun `a partial opening write leaves an empty file`() {
        createPartDir()
        val writer = writer(openFile = { PartlyFailingFile(it, failingAppend = 1) })

        writer.handOver(opening())
        writer.handOver(change(1))
        awaitWorker()

        assertEquals(0L, journalFile().length())
        assertSame(StateJournalRead.Absent, read())
        assertStoppedOnce()
    }

    @Test
    fun `a failed truncate leaves no stop record`() {
        createPartDir()
        val writer = writer(openFile = { PartlyFailingFile(it, failingAppend = 3, truncateFails = true) })

        listOf(opening(), change(1), change(2), change(3)).forEach(writer::handOver)
        awaitWorker()

        val contents = readContents()
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertFalse(contents.showsStop)
        assertTrue(contents.cutShort)
        assertEquals(2, errorHandler.sdkErrorMessages.size)
        assertStoppedOnce()
    }

    @Test
    fun `a missing part folder stops the journal with one error`() {
        val writer = writer()

        writer.handOver(opening())
        awaitWorker()

        assertFalse(journalFile().exists())
        assertTrue(target.failed)
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals(HandOverResult.REFUSED, writer.handOver(change(1)))
        assertStoppedOnce()
    }

    @Test
    fun `a worker that throws on submit stops the journal at once and refuses what follows`() {
        createPartDir()
        executor.shutdown()
        val writer = writer()

        assertEquals(HandOverResult.STOPPED_NOW, writer.handOver(opening()))
        assertEquals(HandOverResult.REFUSED, writer.handOver(change(1)))

        assertEquals(1, listener.stopped.get())
        // the recorder counts a stop it learns of from the hand-over
        assertTrue(telemetryService.appliedLimits.isEmpty())
        assertFalse(journalFile().exists())
    }

    @Test
    fun `a worker that cancels what it is handed stops the journal at once`() {
        createPartDir()
        executor.shutdownNow()
        executor = ScheduledThreadPoolExecutor(1) { runnable, _ -> (runnable as? Future<*>)?.cancel(false) }
        executor.shutdown()
        val writer = writer()

        assertEquals(HandOverResult.STOPPED_NOW, writer.handOver(opening()))
        assertEquals(HandOverResult.REFUSED, writer.handOver(change(1)))
        assertEquals(1, listener.stopped.get())
    }

    @Test
    fun `nothing is written once the writer is closed`() {
        createPartDir()
        val writer = writer()
        writer.handOver(opening())
        writer.handOver(change(1))
        awaitWorker()
        executor.submit { writer.close() }.get(WAIT_SECONDS, TimeUnit.SECONDS)

        writer.handOver(change(2))
        awaitWorker()

        assertEquals(listOf(1L), readContents().changes.map { it.seq })
    }

    @Test
    fun `a listener that throws does not stop the journal`() {
        createPartDir()
        val throwing = object : StateAppendListener {
            override fun onAppended(journal: StateJournal, record: StateJournalRecord) = error("listener failed")
            override fun onStopped(journal: StateJournal) = Unit
        }
        val writer = writer(appendListener = throwing)

        listOf(opening(), change(1), close(1)).forEach(writer::handOver)
        awaitWorker()

        assertFalse(readContents().cutShort)
        assertEquals(3, errorHandler.sdkErrorMessages.size)
    }

    private fun writer(
        maxBytes: Long = MAX_BYTES,
        maxRecordBytes: Long = MAX_RECORD_BYTES,
        appendListener: StateAppendListener? = listener,
        openFile: (File) -> AppendOnlyFile = ::StreamAppendOnlyFile,
    ) = StateJournalWriter(
        target = target,
        worker = BackgroundWorker(executor),
        errorHandler = errorHandler,
        telemetryService = telemetryService,
        appendListener = appendListener,
        maxBytes = maxBytes,
        maxRecordBytes = maxRecordBytes,
        openFile = openFile,
    )

    private fun assertStoppedOnce() {
        assertEquals(listOf(StateDropCount.JOURNAL_STOPPED.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
        assertEquals(1, listener.stopped.get())
    }

    private fun createPartDir() = assertTrue(File(sessionsDir, PART.dirName).mkdirs())

    private fun journalFile() = File(File(sessionsDir, PART.dirName), STATE_JOURNAL_FILE_NAME)

    private fun awaitWorker() {
        executor.submit {}.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun read(): StateJournalRead = journalFile().source().buffer().use {
        StateJournalReader(onUndecodable = { throw AssertionError("undecodable record", it) }).read(it)
    }

    private fun readContents(): StateJournalContents = (read() as StateJournalRead.Read).contents

    private fun frameSize(record: StateJournalRecord) = StateJournalFormat.frame(record.toProto()).size

    private class Appended(val journal: StateJournal, val record: StateJournalRecord, val thread: String)

    private class RecordingListener : StateAppendListener {
        val appended = CopyOnWriteArrayList<Appended>()
        val stopped = AtomicInteger()

        override fun onAppended(journal: StateJournal, record: StateJournalRecord) {
            appended.add(Appended(journal, record, Thread.currentThread().name))
        }

        override fun onStopped(journal: StateJournal) {
            stopped.incrementAndGet()
        }
    }

    /**
     * Fails its [failingAppend]th append after writing the first bytes of it, as a full disk does.
     */
    private class PartlyFailingFile(
        file: File,
        private val failingAppend: Int,
        private val truncateFails: Boolean = false,
    ) : AppendOnlyFile {
        private val delegate = StreamAppendOnlyFile(file)
        private var appends = 0

        override val size: Long
            get() = delegate.size

        override fun append(bytes: ByteArray) {
            appends++
            if (appends == failingAppend) {
                delegate.append(bytes.copyOf(PARTIAL_BYTES))
                throw IOException("No space left on device")
            }
            delegate.append(bytes)
        }

        override fun truncate(size: Long) {
            if (truncateFails) {
                throw IOException("Cannot truncate")
            }
            delegate.truncate(size)
        }

        override fun close() = delegate.close()
    }

    private companion object {
        const val WORKER_THREAD_NAME = "journal-worker"
        const val MAX_BYTES = 12L * 1024 * 1024
        const val MAX_RECORD_BYTES = 1024L * 1024
        const val SMALL_RECORD_LIMIT = 64L
        const val PARTIAL_BYTES = 3
        const val THREADS = 4
        const val CHANGES_PER_THREAD = 250
        const val WAIT_SECONDS = 10L
        const val LATER_CHANGE_SEQ = 1_000L
        const val START_MS = 1_700_000_000_000L

        val PART = SessionPartDirectory(
            timestamp = START_MS,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )

        private val OPENING_VALUES = listOf(StateEntry("network", "wifi", false), StateEntry("power", "normal", true))

        fun opening(values: List<StateEntry> = OPENING_VALUES) =
            StateJournalRecord.Opening(0, START_MS, values, mapOf("power" to 2))

        fun change(seq: Long, value: String = "cell") =
            StateJournalRecord.Change(seq, START_MS + seq, "network", value, false, mapOf("emb.app.state.frame" to "main"))

        fun limit(seq: Long) = StateJournalRecord.Limit("network", 100, seq, START_MS + seq)

        fun close(lastSeq: Long) = StateJournalRecord.Close(lastSeq, 0, emptyList(), null)
    }
}
