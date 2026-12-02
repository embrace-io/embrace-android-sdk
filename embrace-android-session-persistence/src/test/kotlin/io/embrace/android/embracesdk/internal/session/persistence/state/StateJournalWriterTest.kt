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
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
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

internal class StateJournalWriterTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var executor: ScheduledThreadPoolExecutor
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var target: SessionPartWriteTarget

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        executor = ScheduledThreadPoolExecutor(1) { runnable -> Thread(runnable, WORKER_THREAD_NAME) }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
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
        val entries = records.map(::TrackedEntry)

        entries.forEach { assertEquals(HandOverResult.HANDED_OVER, writer.handOver(it)) }
        awaitWorker()

        val contents = readContents()
        assertEquals(listOf(1L, 3L), contents.changes.map { it.seq })
        assertEquals(listOf(2L), contents.limits.map { it.seq })
        assertEquals(3L, contents.close?.lastSeq)
        assertFalse(contents.cutShort)
        assertFalse(contents.showsStop)
        assertTrue(entries.all { it.settlements == listOf(true to WORKER_THREAD_NAME) })
        assertFalse(writer.stopped)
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
        assertStoppedOnce(writer)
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
        assertStoppedOnce(writer)
    }

    @Test
    fun `an oversized opening leaves an empty file`() {
        createPartDir()
        val writer = writer(maxRecordBytes = SMALL_RECORD_LIMIT)
        val values = (1..10).map { StateEntry("state$it", "value$it", false) }

        val entries = listOf(opening(values), change(1)).map(::TrackedEntry)
        entries.forEach(writer::handOver)
        awaitWorker()

        assertEquals(0L, journalFile().length())
        assertSame(StateJournalRead.Absent, read())
        assertEquals(listOf(false, false), entries.map { it.written() })
        assertStoppedOnce(writer)
    }

    @Test
    fun `a partial write is truncated before the stop record`() {
        createPartDir()
        val writer = writer(openFile = { PartlyFailingFile(it, failingAppend = 3) })

        val entries = listOf(opening(), change(1), change(2), change(3)).map(::TrackedEntry)
        entries.forEach(writer::handOver)
        awaitWorker()

        val contents = readContents()
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertEquals(listOf(true, true, false, false), entries.map { it.written() })
        assertEquals(listOf(SdkErrorType.StateJournalWriteFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
        assertStoppedOnce(writer)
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
        assertStoppedOnce(writer)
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
        assertStoppedOnce(writer)
    }

    @Test
    fun `a missing part folder stops the journal and leaves the error to the part's other writers`() {
        val writer = writer()
        val opening = TrackedEntry(opening())

        writer.handOver(opening)
        awaitWorker()

        assertFalse(journalFile().exists())
        // the target is not marked failed, which leaves the report to whichever span or metadata writer trips over it next
        assertFalse(target.failed)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
        assertEquals(listOf(false), listOf(opening.written()))
        assertEquals(HandOverResult.REFUSED, writer.handOver(change(1)))
        assertStoppedOnce(writer)
    }

    @Test
    fun `a write that fails once another writer gave the folder up is not reported again`() {
        createPartDir()
        val writer = writer(openFile = { PartlyFailingFile(it, failingAppend = 2) })
        writer.handOver(opening())
        awaitWorker()
        assertTrue(File(sessionsDir, PART.dirName).deleteRecursively())
        assertEquals(null, target.partDir(PART) {})

        writer.handOver(change(1))
        awaitWorker()

        assertTrue(target.failed)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
        assertStoppedOnce(writer)
    }

    @Test
    fun `a worker that throws on submit stops the journal at once and refuses what follows`() {
        createPartDir()
        executor.shutdown()
        val writer = writer()

        val entries = listOf(opening(), change(1)).map(::TrackedEntry)
        assertEquals(HandOverResult.STOPPED_NOW, writer.handOver(entries[0]))
        assertEquals(HandOverResult.REFUSED, writer.handOver(entries[1]))

        // nothing will write either, so what waits on them is told at once, on the thread that handed them over
        assertTrue(entries.all { it.settlements == listOf(false to Thread.currentThread().name) })
        assertTrue(writer.stopped)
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

        val entries = listOf(opening(), change(1)).map(::TrackedEntry)
        assertEquals(HandOverResult.STOPPED_NOW, writer.handOver(entries[0]))
        assertEquals(HandOverResult.REFUSED, writer.handOver(entries[1]))
        assertEquals(listOf(false, false), entries.map { it.written() })
        assertTrue(writer.stopped)
    }

    @Test
    fun `what a drain under way takes is written though a later hand-over fails, and the rest is dropped`() {
        createPartDir()
        val firstAppend = CountDownLatch(1)
        val releaseFirstAppend = CountDownLatch(1)
        val writer = writer(openFile = { GatedFile(it, firstAppend, releaseFirstAppend) })
        val entries = listOf(opening(), change(1), change(2)).map(::TrackedEntry)

        assertEquals(HandOverResult.HANDED_OVER, writer.handOver(entries[0]))
        assertTrue(firstAppend.await(WAIT_SECONDS, TimeUnit.SECONDS))
        // the drain is under way, so this is queued for it without a second drain being asked for
        assertEquals(HandOverResult.HANDED_OVER, writer.handOver(entries[1]))
        executor.shutdown()
        releaseFirstAppend.countDown()
        assertTrue(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))

        assertEquals(HandOverResult.STOPPED_NOW, writer.handOver(entries[2]))
        assertEquals(listOf(true, true, false), entries.map { it.written() })
        assertEquals(listOf(1L), readContents().changes.map { it.seq })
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
    fun `an entry whose settle throws does not stop the journal`() {
        createPartDir()
        val writer = writer()

        listOf(opening(), change(1), close(1)).forEach { record ->
            writer.handOver(object : StateJournalEntry {
                override val record: StateJournalRecord = record
                override fun settle(written: Boolean) = error("settle failed")
            })
        }
        awaitWorker()

        assertFalse(readContents().cutShort)
        assertEquals(3, errorHandler.sdkErrorMessages.size)
    }

    private fun writer(
        maxBytes: Long = MAX_BYTES,
        maxRecordBytes: Long = MAX_RECORD_BYTES,
        openFile: (File) -> AppendOnlyFile = ::StreamAppendOnlyFile,
    ) = StateJournalWriter(
        target = target,
        worker = BackgroundWorker(executor),
        errorHandler = errorHandler,
        telemetryService = telemetryService,
        maxBytes = maxBytes,
        maxRecordBytes = maxRecordBytes,
        openFile = openFile,
    )

    private fun assertStoppedOnce(writer: StateJournalWriter) {
        assertEquals(listOf(StateDropCount.JOURNAL_STOPPED.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
        assertTrue(writer.stopped)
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

    /**
     * Keeps what its journal settled it as, and on which thread.
     */
    private class TrackedEntry(override val record: StateJournalRecord) : StateJournalEntry {
        val settlements = CopyOnWriteArrayList<Pair<Boolean, String>>()

        override fun settle(written: Boolean) {
            settlements.add(written to Thread.currentThread().name)
        }

        fun written(): Boolean? = settlements.singleOrNull()?.first
    }

    /**
     * Holds its first append until [release], once [entered] has said it began.
     */
    private class GatedFile(
        file: File,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : AppendOnlyFile {
        private val delegate = StreamAppendOnlyFile(file)
        private var appends = 0

        override val size: Long
            get() = delegate.size

        override fun append(bytes: ByteArray) {
            if (appends++ == 0) {
                entered.countDown()
                assertTrue(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }
            delegate.append(bytes)
        }

        override fun truncate(size: Long) = delegate.truncate(size)

        override fun close() = delegate.close()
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

        // above an opening of a few states and its process identifier, below one of ten states
        const val SMALL_RECORD_LIMIT = 96L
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
            StateJournalRecord.Opening("test-process", 0, START_MS, values, mapOf("power" to 2))

        fun change(seq: Long, value: String = "cell") =
            StateJournalRecord.Change(seq, START_MS + seq, "network", value, false, mapOf("emb.app.state.frame" to "main"))

        fun limit(seq: Long) = StateJournalRecord.Limit("network", 100, seq, START_MS + seq)

        fun close(lastSeq: Long) = StateJournalRecord.Close(lastSeq, 0, emptyList(), null)
    }
}
