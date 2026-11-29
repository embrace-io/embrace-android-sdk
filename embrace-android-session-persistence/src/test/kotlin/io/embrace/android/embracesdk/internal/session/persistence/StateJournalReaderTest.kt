package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.JournalRecord
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

internal class StateJournalReaderTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var partDir: File

    @Before
    fun setUp() {
        partDir = tempFolder.newFolder("part")
    }

    @Test
    fun `a part with no journal has none to read`() {
        assertSame(StateJournalResult.Absent, StateJournalReader.read(partDir))
    }

    @Test
    fun `an empty file has none to read`() {
        journalFileIn(partDir).writeBytes(ByteArray(0))
        assertSame(StateJournalResult.Absent, StateJournalReader.read(partDir))
    }

    @Test
    fun `a journal that was closed reads in full and is not cut short`() {
        writeJournal(partDir, journalOpen(2), journalChange(3), journalChange(4), journalClose(4))

        val result = read()
        assertFalse(result.decodeFailed)
        with(result.readout) {
            assertEquals(listOf(3L, 4L), changes.map { it.seq })
            assertEquals(4L, checkNotNull(close).lastSeq)
            assertFalse(stopped)
            assertFalse(truncated)
        }
    }

    @Test
    fun `a journal with no close is cut short`() {
        writeJournal(partDir, journalOpen(), journalChange(1))

        with(read().readout) {
            assertEquals(listOf(1L), changes.map { it.seq })
            assertNull(close)
            assertFalse(stopped)
            assertTrue(truncated)
        }
    }

    @Test
    fun `a record cut short at the end of the file is not an error and the records before it are kept`() {
        writeJournal(partDir, journalOpen(), journalChange(1), journalChange(2), journalChange(3))
        // every truncation of the last record, from one byte to all but one, still leaves the first two changes
        val full = journalFileIn(partDir).length()
        val lastSize = framedSize(journalChange(3))
        for (cut in 1 until lastSize) {
            RandomAccessFile(journalFileIn(partDir), "rw").use { it.setLength(full - cut) }
            val result = read()
            assertFalse("cut by $cut", result.decodeFailed)
            assertEquals("cut by $cut", listOf(1L, 2L), result.readout.changes.map { it.seq })
            assertTrue(result.readout.truncated)
            assertFalse(result.readout.stopped)
        }
    }

    @Test
    fun `a stop record ends the journal and the journal is reported as stopped`() {
        val journal = StateJournalFile(partDir)
        journal.append(journalOpen())
        journal.append(journalChange(1))
        journal.append(JournalRecord.Stop)
        journal.close()

        with(read()) {
            assertFalse(decodeFailed)
            assertEquals(listOf(1L), readout.changes.map { it.seq })
            assertTrue(readout.stopped)
            assertTrue(readout.truncated)
        }
    }

    @Test
    fun `a whole record that does not decode stops the reading and is reported`() {
        writeJournal(partDir, journalOpen(), journalChange(1))
        val garbage = byteArrayOf(3, 0x0F, 0x0F, 0x0F)
        journalFileIn(partDir).appendBytes(garbage)
        journalFileIn(partDir).appendBytes(encodeFramed(journalChange(2).toProto()))

        with(read()) {
            assertTrue(decodeFailed)
            assertEquals(listOf(1L), readout.changes.map { it.seq })
            assertTrue(readout.stopped)
        }
    }

    @Test
    fun `a record of the wrong kind in the middle of the journal stops reading and is reported`() {
        writeJournal(partDir, journalOpen(), journalChange(1), journalOpen(5), journalChange(6))

        with(read()) {
            assertTrue(decodeFailed)
            assertEquals(listOf(1L), readout.changes.map { it.seq })
            assertTrue(readout.stopped)
        }
    }

    @Test
    fun `a change whose number is not above the previous one ends the change log there`() {
        val journal = StateJournalFile(partDir)
        journal.append(journalOpen(4))
        journal.append(journalChange(5))
        journal.append(journalChange(6))
        journal.append(journalChange(6))
        journal.append(journalChange(7))
        journal.append(journalClose(7))
        journal.close()

        with(read()) {
            assertFalse(decodeFailed)
            assertEquals(listOf(5L, 6L), readout.changes.map { it.seq })
            assertNull(readout.close)
            assertTrue(readout.stopped)
        }
    }

    @Test
    fun `a first change not above the opening sequence number ends the change log`() {
        writeJournal(partDir, journalOpen(4), journalChange(4), journalChange(5))

        with(read().readout) {
            assertEquals(emptyList<JournalRecord.Change>(), changes)
            assertTrue(stopped)
        }
    }

    @Test
    fun `a journal of an unknown format version is left unread`() {
        val header = StateJournalRecord(header_ = StateJournalHeader(format_version = 99))
        journalFileIn(partDir).writeBytes(encodeFramed(header))
        journalFileIn(partDir).appendBytes(encodeFramed(journalOpen().toProto()))

        assertSame(StateJournalResult.UnreadVersion, StateJournalReader.read(partDir))
    }

    @Test
    fun `a journal of this version is read and one of a version that never existed is left unread`() {
        val current = StateJournalRecord(header_ = StateJournalHeader(format_version = STATE_JOURNAL_FORMAT_VERSION))
        journalFileIn(partDir).writeBytes(encodeFramed(current))
        journalFileIn(partDir).appendBytes(encodeFramed(journalOpen(3).toProto()))
        journalFileIn(partDir).appendBytes(encodeFramed(journalChange(4).toProto()))
        assertEquals(listOf(4L), read().readout.changes.map { it.seq })

        // there is no version before the first, and an empty header decodes as version zero
        val none = StateJournalRecord(header_ = StateJournalHeader(format_version = 0))
        journalFileIn(partDir).writeBytes(encodeFramed(none))
        journalFileIn(partDir).appendBytes(encodeFramed(journalOpen(3).toProto()))
        assertEquals(StateJournalResult.UnreadVersion, StateJournalReader.read(partDir))
    }

    @Test
    fun `a journal that does not begin with an opening record has no change log`() {
        val journal = StateJournalFile(partDir)
        journal.append(journalChange(1))
        journal.close()

        with(read().readout) {
            assertNull(open)
            assertEquals(emptyList<JournalRecord.Change>(), changes)
        }
    }

    @Test
    fun `a source with nothing but a header has none to read`() {
        val buffer = Buffer().write(encodeFramed(headerRecord))
        val result = StateJournalReader.read(buffer)
        assertNull((result as StateJournalResult.Read).readout.open)
    }

    private fun read(): StateJournalResult.Read = StateJournalReader.read(partDir) as StateJournalResult.Read
}
