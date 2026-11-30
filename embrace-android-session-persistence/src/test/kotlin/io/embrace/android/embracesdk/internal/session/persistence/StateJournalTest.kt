package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.NamedStateCount
import io.embrace.android.embracesdk.internal.state.NamedStateValue
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateTally
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.Buffer
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class StateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var progress: StateJournalProgress
    private var progressCalls = 0
    private var stopCalls = 0

    private val directory = SessionPartDirectory(
        timestamp = 1726739283136L,
        uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
        userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    )

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        File(sessionsDir, directory.dirName).mkdirs()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        progress = StateJournalProgress()
        progressCalls = 0
        stopCalls = 0
    }

    @Test
    fun `a journal that was ended reads back as it was written`() {
        val writer = writer()
        val records = listOf(
            opening,
            change(41, "screen-automatic", "CartActivity", attributes),
            limitReached,
            change(44, "network", "none"),
            close,
        )
        records.forEachIndexed(writer::write)
        writer.close()

        val contents = read().contents()
        assertEquals(40L, contents.opening.sequence)
        assertEquals(START_MS, contents.opening.startTimeMs)
        assertEquals(
            listOf("network" to StateValue("wifi"), "screen-automatic" to StateValue("Initializing", true)),
            contents.opening.values.map { it.name to it.value },
        )
        assertEquals(listOf("network" to 3), contents.opening.notInSessionCounts.map { it.name to it.count })
        assertEquals(listOf(41L, 44L), contents.changes.map { it.sequence })
        assertEquals(attributes, contents.changes.first().attributes)
        assertEquals(attributes.keys.toList(), contents.changes.first().attributes.keys.toList())
        assertEquals(START_MS + 41, contents.changes.first().timeMs)
        assertEquals(StateValue("none"), contents.changes.last().value)
        val limit = contents.limits.single()
        assertEquals(listOf<Any?>("network", 2, 43L, START_MS + 43), listOf(limit.name, limit.limit, limit.sequence, limit.timeMs))
        val ended = contents.close!!
        assertEquals(listOf<Any?>(45L, 2, 10_000), listOf(ended.lastSequence, ended.refusedChanges, ended.globalLimit))
        val tally = ended.states.single()
        assertEquals(
            listOf<Any?>("network", 2, 1, 2, StateValue("lte", true), 45L),
            listOf(tally.name, tally.refusedChanges, tally.reportedDrops, tally.limit, tally.finalValue, tally.finalSequence),
        )
        assertFalse(contents.stoppedWhileRunning)
        assertEquals(45L, contents.highestSequence)
        assertEquals(4, progress.writtenOrdinal)
        assertEquals(5, progressCalls)
        assertFalse(progress.stopped)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `an entry is only ever added to the end and its size does not depend on what came before`() {
        val writer = writer()
        writer.write(0, opening)
        var before = journalFile().readBytes()
        val sizes = ArrayList<Int>()
        for (i in 1..1000) {
            writer.write(i, change(40L + i, "network", "wifi"))
            val after = journalFile().readBytes()
            assertArrayEquals(before, after.copyOf(before.size))
            sizes.add(after.size - before.size)
            before = after
        }
        // an entry differs in size from the first only by how many bytes its sequence number takes. These entries are far too
        // short for the length written in front of each to need a second byte, which is the one other thing that could differ
        sizes.forEachIndexed { index, size ->
            assertEquals(sizes.first() + varintWidth(41L + index) - varintWidth(41L), size)
        }
        assertTrue(sizes.all { it < 128 })
        assertEquals(1000, read().contents().changes.size)
    }

    @Test
    fun `a file cut anywhere reads as the entries that are whole`() {
        val writer = writer()
        val records =
            listOf(opening, change(41, "network", "none"), change(42, "network", "wifi"), change(43, "network", "lte"))
        val wholeAt = ArrayList<Long>()
        records.forEachIndexed { index, record ->
            writer.write(index, record)
            wholeAt.add(journalFile().length())
        }
        val whole = journalFile().readBytes()

        for (length in 0..whole.size) {
            val cut = File(tempFolder.root, "cut-$length").apply { writeBytes(whole.copyOf(length)) }
            val result = cut.source().buffer().use { readStateJournal(it) }
            val entriesWhole = wholeAt.count { it <= length }
            if (entriesWhole == 0) {
                assertSame("at $length", StateJournalRead.Absent, result)
            } else {
                val contents = result.contents()
                assertNull("at $length", (result as StateJournalRead.Readable).corruption)
                assertEquals("at $length", (41L until 41L + entriesWhole - 1).toList(), contents.changes.map { it.sequence })
                assertNull(contents.close)
                assertFalse(contents.stoppedWhileRunning)
                assertEquals(40L + entriesWhole - 1, contents.highestSequence)
            }
        }
    }

    @Test
    fun `a missing or empty file or one holding only its version is no journal`() {
        assertSame(StateJournalRead.Absent, decoder().decodeJournal())
        journalFile().writeBytes(ByteArray(0))
        assertSame(StateJournalRead.Absent, decoder().decodeJournal())
        journalFile().writeBytes(STATE_JOURNAL_VERSION_HEADER)
        assertSame(StateJournalRead.Absent, decoder().decodeJournal())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a journal of another version or with no version or not starting with an opening is unusable`() {
        val otherVersion =
            StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = STATE_JOURNAL_FORMAT_VERSION + 1))
        val unversioned = frameOf(opening.toEntry())
        val wrongStart = STATE_JOURNAL_VERSION_HEADER + frameOf(change(1, "network", "wifi").toEntry())
        val garbageStart = STATE_JOURNAL_VERSION_HEADER + frame(byteArrayOf(0x0A, 0x7F, 0x01))
        listOf(otherVersion + frameOf(opening.toEntry()), unversioned, wrongStart, garbageStart).forEach { bytes ->
            journalFile().writeBytes(bytes)
            assertTrue(decoder().decodeJournal() is StateJournalRead.Unusable)
        }
        assertEquals(4, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `reading stops at an entry that is whole and cannot be decoded`() {
        val good = STATE_JOURNAL_VERSION_HEADER + frameOf(opening.toEntry()) + frameOf(change(41, "network", "none").toEntry())
        val tooLong = Buffer().writeByte(0x12).writeByte(0xFF).writeByte(0xFF).writeByte(0xFF).writeByte(0x7F).readByteArray()
        listOf(frame(byteArrayOf(0x0A, 0x7F, 0x01)), tooLong).forEach { bad ->
            journalFile().writeBytes(good + bad + frameOf(change(42, "network", "wifi").toEntry()))
            val result = decoder().decodeJournal() as StateJournalRead.Readable
            assertNotNull(result.corruption)
            assertEquals(listOf(41L), result.contents.changes.map { it.sequence })
            assertTrue(result.contents.stoppedWhileRunning)
            assertNull(result.contents.close)
        }
        assertEquals(2, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `a change whose number does not go up cuts the journal there`() {
        val bytes = STATE_JOURNAL_VERSION_HEADER +
            frameOf(opening.toEntry()) +
            frameOf(change(41, "network", "none").toEntry()) +
            frameOf(change(41, "network", "wifi").toEntry()) +
            frameOf(change(42, "network", "lte").toEntry()) +
            frameOf(close.toEntry())
        journalFile().writeBytes(bytes)
        val contents = decoder().decodeJournal().contents()
        assertEquals(listOf(41L), contents.changes.map { it.sequence })
        assertNull(contents.close)
        assertTrue(contents.stoppedWhileRunning)

        // a first change numbered at or below where the journal opened is out of order too
        journalFile().writeBytes(
            STATE_JOURNAL_VERSION_HEADER + frameOf(opening.toEntry()) + frameOf(change(40, "network", "x").toEntry()),
        )
        assertTrue(decoder().decodeJournal().contents().stoppedWhileRunning)
    }

    @Test
    fun `an entry too large to write stops the journal and marks it`() {
        val writer = writer(maxRecordBytes = 200)
        writer.write(0, opening)
        writer.write(1, change(41, "network", "a"))
        writer.write(2, change(42, "network", "b".repeat(500)))
        val sizeAfterStop = journalFile().length()
        writer.write(3, change(43, "network", "c"))

        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertEquals(1, progress.writtenOrdinal)
        assertEquals(sizeAfterStop, journalFile().length())
        val contents = read().contents()
        assertEquals(listOf(41L), contents.changes.map { it.sequence })
        assertTrue(contents.stoppedWhileRunning)
        assertNull(contents.close)
        assertEquals("StateJournalWriteFail", errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `an opening too large to write means no journal is started`() {
        val writer = writer(maxRecordBytes = 20)
        writer.write(0, opening)
        writer.write(1, change(41, "network", "a"))
        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertFalse(journalFile().exists())
        assertSame(StateJournalRead.Absent, decoder().decodeJournal())
    }

    @Test
    fun `a journal that reaches the file size limit stops with room left for its marker`() {
        val entrySize = frameOf(change(41, "network", "a").toEntry()).size
        val headSize = STATE_JOURNAL_VERSION_HEADER.size + frameOf(opening.toEntry()).size
        val maxBytes = headSize + 3L * entrySize + STATE_JOURNAL_STOP_FRAME.size
        val writer = writer(maxBytes = maxBytes)
        writer.write(0, opening)
        for (i in 1..6) {
            writer.write(i, change(40L + i, "network", "a"))
        }
        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertEquals(maxBytes, journalFile().length())
        val contents = read().contents()
        assertEquals(listOf(41L, 42L, 43L), contents.changes.map { it.sequence })
        assertTrue(contents.stoppedWhileRunning)
    }

    @Test
    fun `after a partial write the file is truncated to its last complete entry and then gets the stop marker`() {
        assertPartialWriteIsCutBackAndMarked(IOException("disk full"))
    }

    @Test
    fun `a partial write that fails with something other than an I-O error is cut back and marked just the same`() {
        assertPartialWriteIsCutBackAndMarked(IllegalStateException("not an I/O error"))
    }

    private fun assertPartialWriteIsCutBackAndMarked(failure: Throwable) {
        val writer = writer()
        val file = writer.withFaultyFile()
        writer.write(0, opening)
        writer.write(1, change(41, "network", "a"))
        val wholeLength = journalFile().length()
        file().failNextAppendWith = failure
        writer.write(2, change(42, "network", "b"))
        writer.write(3, change(43, "network", "c"))

        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertEquals(1, progress.writtenOrdinal)
        assertEquals(wholeLength + STATE_JOURNAL_STOP_FRAME.size, journalFile().length())
        val result = read() as StateJournalRead.Readable
        assertNull(result.corruption)
        assertEquals(listOf(41L), result.contents.changes.map { it.sequence })
        assertTrue(result.contents.stoppedWhileRunning)
    }

    @Test
    fun `a write that fails and cannot be cut back leaves no marker`() {
        val writer = writer()
        val file = writer.withFaultyFile()
        writer.write(0, opening)
        writer.write(1, change(41, "network", "a"))
        file().failNextAppendWith = IOException("disk full")
        file().cutFails = true
        writer.write(2, change(42, "network", "b"))
        assertTrue(progress.stopped)
        // what is left looks like a journal a dying process cut short
        val result = read() as StateJournalRead.Readable
        assertEquals(listOf(41L), result.contents.changes.map { it.sequence })
        assertFalse(result.contents.stoppedWhileRunning)
    }

    @Test
    fun `a journal with no directory to write into is stopped`() {
        File(sessionsDir, directory.dirName).deleteRecursively()
        val writer = writer()
        writer.write(0, opening)
        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertEquals(-1, progress.writtenOrdinal)
    }

    @Test
    fun `the top sequence number is the maximum across all entry kinds`() {
        fun highest(vararg records: StateJournalRecord): Long {
            val entries = records.flatMap { frameOf(it.toEntry()).toList() }.toByteArray()
            journalFile().writeBytes(STATE_JOURNAL_VERSION_HEADER + entries)
            return decoder().decodeJournal().contents().highestSequence
        }
        assertEquals(40L, highest(opening))
        assertEquals(41L, highest(opening, change(41, "network", "a")))
        assertEquals(43L, highest(opening, change(41, "network", "a"), limitReached))
        assertEquals(45L, highest(opening, change(41, "network", "a"), limitReached, close))
    }

    @Test
    fun `an entry that fails before any of its bytes are written leaves the file whole and still gets the marker`() {
        val writer = writer()
        val file = writer.withFaultyFile()
        writer.write(0, opening)
        writer.write(1, change(41, "network", "a"))
        val wholeLength = journalFile().length()
        file().failNextSizeRead = true
        writer.write(2, change(42, "network", "b"))
        writer.write(3, change(43, "network", "c"))

        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertEquals(1, progress.writtenOrdinal)
        assertEquals(wholeLength + STATE_JOURNAL_STOP_FRAME.size, journalFile().length())
        val result = read() as StateJournalRead.Readable
        assertNull(result.corruption)
        assertEquals(listOf(41L), result.contents.changes.map { it.sequence })
        assertTrue(result.contents.stoppedWhileRunning)
    }

    @Test
    fun `a failure while a failed write is being dealt with adds nothing more to the file`() {
        val writer = writer()
        val file = writer.withFaultyFile()
        writer.write(0, opening)
        val openingLength = journalFile().length()
        writer.write(1, change(41, "network", "a"))
        val wholeLength = journalFile().length()

        // half of the next entry lands, it cannot be cut away again, and then even reporting the failure fails
        file().failNextAppendWith = IOException("disk full")
        file().cutFails = true
        errorHandler.throwOnSdkError = true
        runCatching { writer.write(2, change(42, "network", "b")) }
        errorHandler.throwOnSdkError = false

        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        // the next entry is as long as the one before it, and nothing follows the half of it that was written
        assertEquals(wholeLength + (wholeLength - openingLength) / 2, journalFile().length())
        val result = read() as StateJournalRead.Readable
        assertEquals(listOf(41L), result.contents.changes.map { it.sequence })
        assertFalse(result.contents.stoppedWhileRunning)
    }

    @Test
    fun `when the very first entry is torn by a failed write, no bytes and no marker remain and readers find no journal`() {
        val writer = writer()
        writer.fileOpener = { file, _ -> FaultyJournalFile(file).also { it.failNextAppendWith = IOException("disk full") } }
        writer.write(0, opening)
        writer.write(1, change(41, "network", "a"))

        assertTrue(progress.stopped)
        assertEquals(1, stopCalls)
        assertEquals(-1, progress.writtenOrdinal)
        assertEquals(0L, journalFile().length())
        assertTrue(read() is StateJournalRead.Absent)
    }

    @Test
    fun `an entry the worker turns away still counts as handed over when a write already running picks it up`() {
        val firstWriteStarted = CountDownLatch(1)
        val letFirstWriteGo = CountDownLatch(1)
        val writer = writer()
        writer.fileOpener = { file, _ ->
            FaultyJournalFile(file).also {
                it.beforeNextAppend = {
                    firstWriteStarted.countDown()
                    letFirstWriteGo.await(5, TimeUnit.SECONDS)
                }
            }
        }

        // a worker that, once told to, takes no new task, and before saying so lets the task it is running finish its queue
        var takesWork = true
        val executor = object : ScheduledThreadPoolExecutor(1) {
            override fun submit(task: Runnable): Future<*> {
                if (takesWork) {
                    return super.submit(task)
                }
                letFirstWriteGo.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (progress.writtenOrdinal < 1 && System.nanoTime() < deadline) {
                    Thread.sleep(1)
                }
                throw RejectedExecutionException("shut down")
            }
        }
        try {
            val sink = QueuedStateJournalSink(BackgroundWorker(executor), writer, progress)
            sink.append(0, opening)
            assertTrue(firstWriteStarted.await(5, TimeUnit.SECONDS))

            // the running write appends this entry although no new task could be queued for it, so nothing is reported back
            takesWork = false
            sink.append(1, change(41, "network", "a"))
            assertEquals(1, progress.writtenOrdinal)

            // after that first refusal every later entry is turned away without being queued, and the caller is told
            val refused = runCatching { sink.append(2, change(42, "network", "b")) }.exceptionOrNull()
            assertTrue(refused is RejectedExecutionException)
        } finally {
            executor.shutdownNow()
        }
        val result = read() as StateJournalRead.Readable
        assertEquals(listOf(41L), result.contents.changes.map { it.sequence })
        assertFalse(result.contents.stoppedWhileRunning)
    }

    /**
     * Makes [this] writer open a [FaultyJournalFile], and returns a way to reach that file once the first write has opened it.
     */
    private fun StateJournalWriter.withFaultyFile(): () -> FaultyJournalFile {
        var opened: FaultyJournalFile? = null
        fileOpener = { file, _ -> FaultyJournalFile(file).also { opened = it } }
        return { checkNotNull(opened) }
    }

    /**
     * A journal file that can be told to fail at its next append, at every cut or at the next read of its size.
     */
    private class FaultyJournalFile(file: File) : StateJournalFile {
        private val out = FileOutputStream(file, true)
        private var length = file.length()

        /** Thrown by the next append, once half of its bytes have been written. */
        var failNextAppendWith: Throwable? = null

        /** Whether cutting the file back fails. */
        var cutFails = false

        /** Whether the next read of the size fails. */
        var failNextSizeRead = false

        /** Run once, at the start of the next append. */
        var beforeNextAppend: (() -> Unit)? = null

        override val size: Long
            get() {
                if (failNextSizeRead) {
                    failNextSizeRead = false
                    error("failed ahead of the write")
                }
                return length
            }

        override fun append(bytes: ByteArray) {
            beforeNextAppend?.also { beforeNextAppend = null }?.invoke()
            val failure = failNextAppendWith
            if (failure != null) {
                failNextAppendWith = null
                out.write(bytes, 0, bytes.size / 2)
                throw failure
            }
            out.write(bytes)
            length += bytes.size
        }

        override fun cutBackTo(length: Long) {
            if (cutFails) {
                throw IOException("cannot cut")
            }
            out.channel.truncate(length)
            this.length = length
        }

        override fun close() = out.close()
    }

    private fun writer(maxBytes: Long = MAX_PART_FILE_BYTES, maxRecordBytes: Long = MAX_RECORD_BYTES) = StateJournalWriter(
        target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { directory },
        errorHandler = errorHandler,
        progress = progress,
        maxBytes = maxBytes,
        maxRecordBytes = maxRecordBytes,
        onProgress = { progressCalls++ },
        onStopped = { stopCalls++ },
    )

    /**
     * How many bytes a number takes in the file, which writes seven bits of it to a byte.
     */
    private fun varintWidth(number: Long): Int {
        var width = 1
        var rest = number ushr 7
        while (rest != 0L) {
            width++
            rest = rest ushr 7
        }
        return width
    }

    private fun journalFile() = File(File(sessionsDir, directory.dirName), STATE_JOURNAL_FILE_NAME)

    private fun read(): StateJournalRead = journalFile().source().buffer().use { readStateJournal(it) }

    private fun decoder() = SessionPartDecoder(errorHandler)

    /** Reads the journal the way a part is read for delivery, which also reports what could not be used. */
    private fun SessionPartDecoder.decodeJournal(): StateJournalRead {
        val source = FileSessionPartSource(File(sessionsDir, directory.dirName))
        return readStateJournalFile(source)
    }

    private fun StateJournalRead.contents(): StateJournalContents = (this as StateJournalRead.Readable).contents

    private fun frame(payload: ByteArray): ByteArray =
        Buffer().writeByte(0x12).writeByte(payload.size).write(payload).readByteArray()

    private fun change(sequence: Long, name: String, value: String, attributes: Map<String, String> = emptyMap()) =
        StateJournalRecord.Change(sequence, START_MS + sequence, name, StateValue(value), attributes)

    private companion object {
        const val START_MS = 1_700_000_000_000L

        val attributes = linkedMapOf("smoothness.dropped_frames" to "3", "smoothness.expected_frames" to "120")

        val opening = StateJournalRecord.Opening(
            sequence = 40,
            startTimeMs = START_MS,
            values = listOf(
                NamedStateValue("network", StateValue("wifi")),
                NamedStateValue("screen-automatic", StateValue("Initializing", true)),
            ),
            notInSessionCounts = listOf(NamedStateCount("network", 3)),
        )

        val limitReached = StateJournalRecord.LimitReached("network", 2, 43, START_MS + 43)

        val close = StateJournalRecord.Close(
            lastSequence = 45,
            refusedChanges = 2,
            states = listOf(StateTally("network", 2, 1, 2, StateValue("lte", true), 45)),
            globalLimit = 10_000,
        )
    }
}
