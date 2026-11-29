package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class StateJournalFileTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var partDir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        partDir = tempFolder.newFolder("part")
        file = journalFileIn(partDir)
    }

    @Test
    fun `a journal that was never appended to leaves no file`() {
        StateJournalFile(partDir).close()
        assertFalse(file.exists())
    }

    @Test
    fun `each change adds one record to the end and the thousandth adds as many bytes as the second`() {
        val journal = StateJournalFile(partDir)
        assertTrue(journal.append(journalOpen()))
        val lengths = mutableListOf<Long>()
        val sizeOfOneRecord = framedSize(journalChange(1_000))
        for (i in 0 until 1_000) {
            assertTrue(journal.append(journalChange(seq = 1_000L + i)))
            lengths.add(file.length())
        }
        journal.close()

        val deltas = lengths.zipWithNext { before, after -> after - before }
        assertEquals(999, deltas.size)
        assertTrue("every append added the bytes of one record", deltas.all { it == sizeOfOneRecord.toLong() })
    }

    @Test
    fun `an append leaves everything already written as it was`() {
        val journal = StateJournalFile(partDir)
        journal.append(journalOpen())
        journal.append(journalChange(1))
        val before = file.readBytes()

        journal.append(journalChange(2))
        journal.append(journalClose(2))
        journal.close()

        val after = file.readBytes()
        assertTrue(after.size > before.size)
        assertArrayEquals(before, after.copyOf(before.size))
    }

    @Test
    fun `a record is appended after a header as the first thing written`() {
        val journal = StateJournalFile(partDir)
        journal.append(journalOpen())
        journal.close()

        assertEquals(encodeFramed(headerRecord).size + framedSize(journalOpen()), file.length().toInt())
        val result = StateJournalReader.read(partDir) as StateJournalResult.Read
        assertEquals(0L, checkNotNull(result.readout.open).seq)
    }

    @Test
    fun `the writer stops at the first record past the file limit, refuses every later one and appends a stop record`() {
        val open = journalOpen()
        val change = journalChange(1)
        val stopSize = encodeFramed(stopRecord).size
        // room for the header, the opening record and two changes, plus a stop record
        val limit = encodeFramed(headerRecord).size + framedSize(open) + 2 * framedSize(change) + stopSize
        val journal = StateJournalFile(file, limit.toLong(), MAX_TEST_RECORD_BYTES)

        assertTrue(journal.append(open))
        assertTrue(journal.append(journalChange(1)))
        assertTrue(journal.append(journalChange(2)))
        assertFalse(journal.stopped)
        assertFalse(journal.append(journalChange(3)))
        assertTrue(journal.stopped)
        // a record small enough to fit is still refused, so nothing is missing from the middle
        assertFalse(journal.append(journalClose(3)))
        assertFalse(journal.append(journalChange(4, name = "a", value = "")))
        journal.close()

        assertTrue(file.length() <= limit)
        val readout = (StateJournalReader.read(partDir) as StateJournalResult.Read).readout
        assertEquals(listOf(1L, 2L), readout.changes.map { it.seq })
        assertTrue(readout.stopped)
        assertTrue(readout.truncated)
    }

    @Test
    fun `a stop record fits under the limit even when the last record to fit fills it`() {
        val open = journalOpen()
        val stopSize = encodeFramed(stopRecord).size
        val limit = encodeFramed(headerRecord).size + framedSize(open) + framedSize(journalChange(1)) + stopSize
        val journal = StateJournalFile(file, limit.toLong(), MAX_TEST_RECORD_BYTES)

        assertTrue(journal.append(open))
        assertTrue(journal.append(journalChange(1)))
        assertFalse(journal.append(journalChange(2)))
        journal.close()

        assertEquals(limit.toLong(), file.length())
    }

    @Test
    fun `a record over the record size limit stops the writer and a later small record is refused`() {
        val small = journalChange(1)
        val journal = StateJournalFile(file, MAX_TEST_FILE_BYTES, framedSize(small).toLong())
        assertTrue(journal.append(journalOpen()))
        assertTrue(journal.append(small))

        assertFalse(journal.append(journalChange(2, value = "a much longer value than the record limit allows")))
        assertTrue(journal.stopped)
        assertFalse(journal.append(journalChange(3)))
        journal.close()

        val readout = (StateJournalReader.read(partDir) as StateJournalResult.Read).readout
        assertEquals(listOf(1L), readout.changes.map { it.seq })
        assertTrue(readout.stopped)
    }

    @Test
    fun `an opening record over the record size limit leaves no file`() {
        val journal = StateJournalFile(file, MAX_TEST_FILE_BYTES, 10)

        assertFalse(journal.append(journalOpen(values = listOf("foreground" to StateValue.of("x")))))
        assertTrue(journal.stopped)
        assertFalse(journal.append(journalOpen()))
        journal.close()

        assertFalse(file.exists())
    }

    @Test
    fun `an opening record over the file size limit leaves no file`() {
        val journal = StateJournalFile(file, 10, MAX_TEST_RECORD_BYTES)

        assertFalse(journal.append(journalOpen()))
        journal.close()

        assertFalse(file.exists())
    }

    @Test
    fun `every record kind is read back as it was appended`() {
        val records = listOf<JournalRecord>(
            journalOpen(5, 1_234, listOf("a" to StateValue.of("x", true)), mapOf("a" to 3)),
            journalChange(6, "a", "y", 1_500, attributes = mapOf("k" to "v")),
            JournalRecord.Limit("a", 1, 7, 1_600),
            JournalRecord.Limit(null, 9, 8, 1_700),
            journalClose(8, 2, listOf(stateClose("a", 2, "y", limit = 1, finalSeq = 6)), globalLimit = 9),
        )
        writeJournal(partDir, *records.toTypedArray())

        val readout = (StateJournalReader.read(partDir) as StateJournalResult.Read).readout
        assertEquals(5L, checkNotNull(readout.open).seq)
        assertEquals(1_234L, readout.open?.startMs)
        assertEquals(mapOf("a" to 3), readout.open?.notInSessionCounts)
        assertTrue(checkNotNull(readout.open).values.single().second.system)
        with(readout.changes.single()) {
            assertEquals(mapOf("k" to "v"), attributes)
            assertEquals(1_500L, timeMs)
        }
        assertEquals(listOf("a", null), readout.limits.map { it.name })
        assertEquals(6L, checkNotNull(readout.close).states.single().finalSeq)
        assertFalse(readout.truncated)
    }

    private companion object {
        const val MAX_TEST_FILE_BYTES = 1_000_000L
        const val MAX_TEST_RECORD_BYTES = 10_000L
    }
}
