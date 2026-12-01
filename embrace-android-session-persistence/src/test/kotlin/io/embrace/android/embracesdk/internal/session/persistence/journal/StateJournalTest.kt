package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateAttribute
import io.embrace.android.embracesdk.internal.state.journal.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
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
import java.io.IOException
import java.io.RandomAccessFile

internal class StateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var partDir: File
    private lateinit var file: File
    private val failures = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        partDir = tempFolder.newFolder("part")
        file = File(partDir, StateJournalFormat.FILE_NAME)
        failures.clear()
    }

    @Test
    fun `each append leaves earlier bytes identical and adds a frame of constant size`() {
        val writer = writer()
        writer.append(open(sequence = 0, values = emptyList()))
        var before = file.readBytes()
        val sizes = HashMap<Long, Int>()
        for (sequence in listOf(1L, 2L, 127L, 128L, 1000L, 16384L)) {
            assertTrue(writer.append(change(sequence, "network", "wifi", timestampMs = START_MS)))
            val after = file.readBytes()
            assertArrayEquals(before, after.copyOf(before.size))
            sizes[sequence] = after.size - before.size
            before = after
        }
        assertEquals(sizes[1L], sizes[2L])
        assertEquals(sizes[1L], sizes[127L])
        assertEquals(sizes.getValue(1L) + 1, sizes[128L])
        assertEquals(sizes.getValue(1L) + 1, sizes[1000L])
        assertEquals(sizes.getValue(1L) + 2, sizes[16384L])
    }

    @Test
    fun `a file truncated mid-frame reads up to its last complete frame`() {
        val writer = writer()
        writer.append(open(sequence = 7))
        (8L..12L).forEach { writer.append(change(it, "network", "v$it")) }
        val whole = file.length()
        writer.append(change(13, "network", "cut off part way"))
        val full = file.length()

        // the process died while the last record was being written
        truncate(full - 5)
        var contents = read() as StateJournalContents
        assertFalse(contents.closed)
        assertFalse(contents.stopped)
        assertNull(contents.failure)
        assertEquals(12L, contents.highestSequence)
        assertEquals("v12", checkNotNull(contents.lastListedValues().valueOf("network")).text)
        assertTrue(contents.possiblyStaleStates().isEmpty())

        // cut just after its length is declared: still the same journal
        truncate(whole + 2)
        contents = read() as StateJournalContents

        // header plus three bytes of the first frame: Absent
        truncate(StateJournalFormat.HEADER.size + 3L)
        assertSame(ReadStateJournal.Absent, read())
        truncate(StateJournalFormat.HEADER.size.toLong())
        assertSame(ReadStateJournal.Absent, read())
        truncate(0)
        assertSame(ReadStateJournal.Absent, read())
        file.delete()
        assertSame(ReadStateJournal.Absent, read())
    }

    @Test
    fun `a complete frame with invalid protobuf ends reading, sets failure and reads as stopped`() {
        val writer = writer()
        writer.append(open(sequence = 0))
        writer.append(change(1, "network", "a"))
        val goodEnd = file.length()
        writer.append(change(2, "network", "b"))
        writer.append(change(3, "network", "c"))

        // overwrite the body of the second change with bytes that are not a record, leaving its declared length alone
        RandomAccessFile(file, "rw").use { randomAccessFile ->
            randomAccessFile.seek(goodEnd + 2)
            randomAccessFile.write(byteArrayOf(0x7f, 0x7f, 0x7f, 0x7f))
        }
        val contents = read() as StateJournalContents
        assertTrue(contents.stopped)
        assertNotNull(contents.failure)
        assertEquals(setOf("network", "screen-automatic", "power"), contents.possiblyStaleStates())

        // a frame whose length prefix exceeds MAX_RECORD_BYTES: same result
        truncate(goodEnd)
        file.appendBytes(byteArrayOf(0x12, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f))
        val oversized = StateJournalReader().read(partDir) as StateJournalContents
        assertTrue(oversized.stopped)
        assertNotNull(oversized.failure)
    }

    @Test
    fun `a non-increasing sequence number ends reading at that record`() {
        file.writeBytes(
            StateJournalFormat.HEADER +
                open(sequence = 5).toEntry().toFrame() +
                change(6, "network", "a").toEntry().toFrame() +
                change(9, "network", "b").toEntry().toFrame() +
                change(9, "network", "c").toEntry().toFrame() +
                change(10, "network", "d").toEntry().toFrame(),
        )
        val contents = read() as StateJournalContents
        assertTrue(contents.stopped)
        assertNull(contents.failure)

        // the first change has to be above the number the journal opened at
        file.writeBytes(
            StateJournalFormat.HEADER + open(sequence = 5).toEntry().toFrame() + change(5, "network", "a").toEntry().toFrame(),
        )
        assertTrue((read() as StateJournalContents).stopped)
    }

    @Test
    fun `a repeated Open frame sets failure like an invalid frame, and frames after Close are not parsed`() {
        file.writeBytes(
            StateJournalFormat.HEADER +
                open(sequence = 0).toEntry().toFrame() +
                change(1, "network", "a").toEntry().toFrame() +
                open(sequence = 1).toEntry().toFrame() +
                change(2, "network", "b").toEntry().toFrame(),
        )
        val reopened = read() as StateJournalContents
        assertTrue(reopened.stopped)
        assertNotNull(reopened.failure)

        val close = StateJournalRecord.Close(lastSequence = 1, refusedChanges = 0, globalLimit = null, states = emptyList())
        file.writeBytes(
            StateJournalFormat.HEADER +
                open(sequence = 0).toEntry().toFrame() +
                change(1, "network", "a").toEntry().toFrame() +
                close.toEntry().toFrame() +
                byteArrayOf(0x12, 0x02, 0x7f, 0x7f) +
                change(2, "network", "b").toEntry().toFrame(),
        )
        val closed = read() as StateJournalContents
        assertTrue(closed.closed)
        assertFalse(closed.stopped)
        assertNull(closed.failure)
    }

    @Test
    fun `an unknown format version or a non-journal file is Unusable`() {
        val opening = open(sequence = 0).toEntry().toFrame()
        val otherVersion = StateJournalFile.ADAPTER.encode(StateJournalFile(format_version = StateJournalFormat.FORMAT_VERSION + 1))

        // in none of these does the first frame fail to parse, so undecodedRecord stays null
        file.writeBytes(otherVersion + opening)
        assertNull((read() as ReadStateJournal.Unusable).undecodedRecord)

        file.writeBytes(opening)
        assertNull((read() as ReadStateJournal.Unusable).undecodedRecord)

        file.writeBytes(StateJournalFormat.HEADER + change(1, "network", "a").toEntry().toFrame())
        assertNull((read() as ReadStateJournal.Unusable).undecodedRecord)
    }

    @Test
    fun `a complete first frame that fails to parse reads as Unusable with undecodedRecord set`() {
        val undecodable = listOf(
            // a body that is not a record
            byteArrayOf(0x12, 0x02, 0x7f, 0x7f),
            // a record of no known kind
            byteArrayOf(0x12, 0x00),
            // a frame that is neither the version nor a record
            byteArrayOf(0x1a, 0x00),
            // a length prefix above MAX_RECORD_BYTES
            byteArrayOf(0x12, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f),
            // a tag no frame can have
            byteArrayOf(0x00, 0x00),
        )
        undecodable.forEach { first ->
            file.writeBytes(StateJournalFormat.HEADER + first + open(sequence = 0).toEntry().toFrame())
            assertNotNull((read() as ReadStateJournal.Unusable).undecodedRecord)
        }

        // a file that ends part way through its first frame reads as Absent
        file.writeBytes(StateJournalFormat.HEADER + byteArrayOf(0x12, 0x04, 0x7f))
        assertTrue(read() is ReadStateJournal.Absent)
    }

    @Test
    fun `a source that throws while the first frame is read gives Unusable without undecodedRecord`() {
        // the version and the start of a frame arrive, and the next read fails
        val failing = object : Source {
            private var served = false

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (served) {
                    throw IOException("read failed")
                }
                served = true
                val bytes = StateJournalFormat.HEADER + byteArrayOf(0x12, 0x04, 0x7f)
                sink.write(bytes)
                return bytes.size.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }
        val result = StateJournalReader().read(failing.buffer()) as ReadStateJournal.Unusable
        assertTrue(result.cause is IOException)
        assertNull(result.undecodedRecord)
    }

    @Test
    fun `a record over the size budget stops the writer, which appends a stop frame and rejects later records`() {
        val opening = StateJournalFormat.HEADER.size + open(sequence = 0).toEntry().toFrame().size
        val record = change(1, "network", "wifi").toEntry().toFrame().size
        val limit = opening + 2L * record + StateJournalFormat.STOP_FRAME.size
        val writer = writer(maxBytes = limit)
        assertTrue(writer.append(open(sequence = 0)))
        assertTrue(writer.append(change(1, "network", "wifi")))
        assertTrue(writer.append(change(2, "network", "none")))
        assertFalse(writer.append(change(3, "network", "wifi")))
        assertTrue(writer.stopped)
        assertFalse(writer.append(change(4, "network", "x")))
        assertEquals(limit, file.length())

        val contents = read() as StateJournalContents
        assertTrue(contents.stopped)
        assertFalse(contents.closed)

        // one record over the limit for a record stops it the same way
        file.delete()
        val small = writer(maxRecordBytes = 64)
        assertTrue(small.append(open(sequence = 0, values = emptyList())))
        assertFalse(small.append(change(1, "network", "v".repeat(100))))
        assertTrue((read() as StateJournalContents).stopped)

        // an opening over that limit means nothing at all is written
        file.delete()
        val tiny = writer(maxRecordBytes = 8)
        assertFalse(tiny.append(open(sequence = 0)))
        assertTrue(tiny.stopped)
        assertFalse(tiny.append(change(1, "network", "wifi")))
        assertSame(ReadStateJournal.Absent, read())
        assertFalse(file.exists() && file.length() > 0)
    }

    @Test
    fun `a failed write truncates the file to the last complete frame and appends a stop frame when possible`() {
        // the third append writes half a record and fails
        var storage = FailingStorage(file, failOnAppend = 3)
        var writer = StateJournalWriter(storage, onFailure = failures::add)
        assertTrue(writer.append(open(sequence = 0)))
        assertTrue(writer.append(change(1, "network", "a")))
        val whole = file.length()
        assertFalse(writer.append(change(2, "network", "b")))
        assertTrue(writer.stopped)
        assertEquals(1, failures.size)
        assertEquals(whole + StateJournalFormat.STOP_FRAME.size, file.length())
        var contents = read() as StateJournalContents
        assertTrue(contents.stopped)

        // truncate() also throws: no stop frame, and the reader sees a torn tail
        file.delete()
        storage = FailingStorage(file, failOnAppend = 3, failTruncate = true)
        writer = StateJournalWriter(storage, onFailure = failures::add)
        writer.append(open(sequence = 0))
        writer.append(change(1, "network", "a"))
        assertFalse(writer.append(change(2, "network", "b")))
        assertTrue(file.length() > whole)
        contents = read() as StateJournalContents
        assertFalse(contents.stopped)

        // where the mark cannot be written either, the cut alone stands
        file.delete()
        storage = FailingStorage(file, failOnAppend = 3, failEveryAppendAfter = true)
        writer = StateJournalWriter(storage, onFailure = failures::add)
        writer.append(open(sequence = 0))
        writer.append(change(1, "network", "a"))
        assertFalse(writer.append(change(2, "network", "b")))
        assertEquals(whole, file.length())
        assertFalse((read() as StateJournalContents).stopped)

        // a failed write of the opening leaves an empty file and no mark
        file.delete()
        storage = FailingStorage(file, failOnAppend = 1)
        writer = StateJournalWriter(storage, onFailure = failures::add)
        assertFalse(writer.append(open(sequence = 0)))
        assertTrue(writer.stopped)
        assertEquals(0L, file.length())
        assertSame(ReadStateJournal.Absent, read())
    }

    private fun writer(maxBytes: Long = MAX_PART_FILE_BYTES, maxRecordBytes: Long = MAX_RECORD_BYTES) =
        StateJournalWriter(FileStateJournalStorage(file), maxBytes, maxRecordBytes, onFailure = failures::add)

    private fun read(): ReadStateJournal = StateJournalReader().read(partDir)

    private fun truncate(size: Long) {
        RandomAccessFile(file, "rw").use { it.setLength(size) }
    }

    private fun open(
        sequence: Long,
        values: List<Pair<String, StateValue>> = DEFAULT_VALUES,
        counts: List<StateCount> = emptyList(),
    ) = StateJournalRecord.Open(
        partStartMs = START_MS,
        snapshot = StateSnapshot.of(sequence, values.map { it.first }, values.map { it.second }),
        notInSessionCounts = counts,
    )

    private fun change(
        sequence: Long,
        name: String,
        value: String,
        generated: Boolean = false,
        attributes: List<StateAttribute> = emptyList(),
        timestampMs: Long = START_MS + sequence,
    ) = StateJournalRecord.Change(sequence, timestampMs, name, StateValue.of(value, generated), attributes)

    /**
     * Writes to a real file, failing one append after half its bytes are down, and optionally failing the repair too.
     */
    private class FailingStorage(
        file: File,
        private val failOnAppend: Int,
        private val failTruncate: Boolean = false,
        private val failEveryAppendAfter: Boolean = false,
    ) : StateJournalStorage {

        private val real = FileStateJournalStorage(file)
        private var appends = 0

        override fun append(bytes: ByteArray) {
            appends++
            if (appends == failOnAppend) {
                real.append(bytes.copyOf(bytes.size / 2))
                throw IOException("disk full")
            }
            if (failEveryAppendAfter && appends > failOnAppend) {
                throw IOException("disk full")
            }
            real.append(bytes)
        }

        override fun truncate(size: Long) {
            if (failTruncate) {
                throw IOException("cannot truncate")
            }
            real.truncate(size)
        }

        override fun close() = real.close()
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        val DEFAULT_VALUES = listOf(
            "network" to StateValue.of("wifi"),
            "screen-automatic" to StateValue.of("Home"),
            "power" to StateValue.of("unknown"),
        )
    }
}
