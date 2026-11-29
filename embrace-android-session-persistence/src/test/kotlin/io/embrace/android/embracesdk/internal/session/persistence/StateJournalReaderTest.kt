package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateCloseEntry
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateJournalReaderTest {

    private fun read(bytes: ByteArray): StateJournalRead = readStateJournal(Buffer().write(bytes))

    private fun readRecords(vararg records: StateJournalRecord): StateJournalRead.Read =
        read(journalBytes(records.toList())) as StateJournalRead.Read

    @Test
    fun `a file cut short anywhere inside its last record reads every record before it`() {
        val whole = listOf(openingRecord(), changeRecord(6), changeRecord(7, attributes = mapOf("k" to "v")))
        val kept = journalBytes(whole.dropLast(1)).size
        val full = journalBytes(whole)

        for (cut in kept until full.size) {
            val read = read(full.copyOf(cut)) as StateJournalRead.Read
            assertEquals("cut at $cut", listOf(6L), read.contents.changes.map { it.seq })
            assertNull("cut at $cut", read.corruption)
            assertFalse("cut at $cut", read.contents.stopped)
        }
        val complete = read(full) as StateJournalRead.Read
        assertEquals(listOf(6L, 7L), complete.contents.changes.map { it.seq })
    }

    @Test
    fun `a complete record that does not decode ends reading and marks the journal stopped`() {
        val undecodable = byteArrayOf(0x12, 0x01, 0x0E)
        val bytes = journalBytes(listOf(openingRecord(), changeRecord(6))) + undecodable +
            changeRecord(7).toEntryBytes()

        val read = read(bytes) as StateJournalRead.Read
        assertEquals(listOf(6L), read.contents.changes.map { it.seq })
        assertNotNull(read.corruption)
        assertTrue(read.contents.stopped)
    }

    @Test
    fun `a change not numbered above the one before ends reading`() {
        val repeated = readRecords(openingRecord(), changeRecord(6), changeRecord(6), changeRecord(7))
        assertEquals(listOf(6L), repeated.contents.changes.map { it.seq })
        assertTrue(repeated.contents.stopped)

        val atOpening = readRecords(openingRecord(seq = 5), changeRecord(5), changeRecord(6))
        assertEquals(emptyList<Long>(), atOpening.contents.changes.map { it.seq })
        assertTrue(atOpening.contents.stopped)

        val below = readRecords(openingRecord(seq = 5), changeRecord(6), changeRecord(4))
        assertEquals(listOf(6L), below.contents.changes.map { it.seq })
        assertTrue(below.contents.stopped)
    }

    @Test
    fun `a stop record ends reading with the journal stopped and no close`() {
        val read = readRecords(openingRecord(), changeRecord(6), StateJournalRecord.Stop, changeRecord(7))
        assertEquals(listOf(6L), read.contents.changes.map { it.seq })
        assertTrue(read.contents.stopped)
        assertNull(read.contents.close)
        assertNull(read.corruption)
    }

    @Test
    fun `a close record is kept and ends reading`() {
        val read = readRecords(openingRecord(), changeRecord(6), closeRecord(), changeRecord(7))
        assertEquals(listOf(6L), read.contents.changes.map { it.seq })
        assertNotNull(read.contents.close)
        assertFalse(read.contents.stopped)
    }

    @Test
    fun `a journal of an unsupported version is unread`() {
        val header = StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = 99))
        assertTrue(read(journalBytes(listOf(openingRecord()), header)) is StateJournalRead.Unread)
    }

    @Test
    fun `a journal with no version record is unread`() {
        val bytes = openingRecord().toEntryBytes() + changeRecord(6).toEntryBytes()
        assertTrue(read(bytes) is StateJournalRead.Unread)
    }

    @Test
    fun `a file that ends before its first entry is whole reads as no journal`() {
        assertEquals(StateJournalRead.Absent, read(ByteArray(0)))
        assertEquals(StateJournalRead.Absent, read(STATE_JOURNAL_VERSION_HEADER))

        val onlyAnOpening = journalBytes(listOf(openingRecord()))
        for (cut in STATE_JOURNAL_VERSION_HEADER.size until onlyAnOpening.size) {
            assertEquals("cut at $cut", StateJournalRead.Absent, read(onlyAnOpening.copyOf(cut)))
        }
        assertTrue(read(onlyAnOpening) is StateJournalRead.Read)
    }

    @Test
    fun `an entry larger than a record may be ends reading and marks the journal stopped`() {
        val small = journalBytes(listOf(openingRecord(), changeRecord(6)))
        val large = changeRecord(7, value = "x".repeat(200)).toEntryBytes()
        val bytes = small + large + changeRecord(8).toEntryBytes()

        val read = readStateJournal(Buffer().write(bytes), maxRecordBytes = 150) as StateJournalRead.Read
        assertEquals(listOf(6L), read.contents.changes.map { it.seq })
        assertTrue(read.contents.stopped)
        assertNotNull(read.corruption)
    }

    @Test
    fun `the bytes of each kind of record are the ones this version of the format fixes`() {
        val records = listOf(
            StateJournalRecord.Opening(
                snapshot = StateSnapshot.of(1, listOf("network" to StateValue("wifi"), "screen" to StateValue("Init", true))),
                partStartTimeMs = 1_000,
                notInSessionCounts = mapOf("network" to 1),
            ),
            StateJournalRecord.Change(2, 2_000, "network", StateValue("cell"), mapOf("k" to "v")),
            StateJournalRecord.LimitReached("network", 100, 3, 3_000),
            StateJournalRecord.LimitReached(null, 10_000, 4, 4_000),
            StateJournalRecord.Close(
                lastSeq = 4,
                refusedChanges = 2,
                globalLimit = 10_000,
                states = listOf(StateCloseEntry("network", 2, 1, 100, StateValue("cell"), 2)),
            ),
        )

        // a journal an earlier build of this version wrote has to read the same after any change to the format's code
        assertEquals(JOURNAL_OF_VERSION_1, journalBytes(records).toHex())
        assertEquals(STOP_ENTRY_OF_VERSION_1, STATE_JOURNAL_STOP_ENTRY.toHex())
        val read = read(JOURNAL_OF_VERSION_1.fromHex()) as StateJournalRead.Read
        assertEquals(records.map(::describe), describe(read).dropLast(1))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val JOURNAL_OF_VERSION_1 =
            "080112370a35080110e8071a0f0a076e6574776f726b1204776966691a100a0673637265656e1204496e69741801220b0a076e657477" +
                "6f726b10011225122309020000000000000010d00f1a076e6574776f726b220463656c6c32060a016b12017612121a100a076e65" +
                "74776f726b1064180320b817120a1a0810904e180420a01f122222200804100218904e22170a076e6574776f726b100218012064" +
                "2a0463656c6c3802"
        const val STOP_ENTRY_OF_VERSION_1 = "12022a00"
    }

    @Test
    fun `a journal whose first entry is not an opening is unread`() {
        assertTrue(read(journalBytes(listOf(changeRecord(6), openingRecord()))) is StateJournalRead.Unread)
        assertTrue(read(journalBytes(listOf(StateJournalRecord.Stop))) is StateJournalRead.Unread)
    }

    @Test
    fun `the highest number is the opening's when there are no changes`() {
        assertEquals(5L, readRecords(openingRecord(seq = 5)).contents.highestSeq)
    }

    @Test
    fun `the highest number is the last change's`() {
        assertEquals(8L, readRecords(openingRecord(seq = 5), changeRecord(6), changeRecord(8)).contents.highestSeq)
    }

    @Test
    fun `a limit record's refused number wins when higher`() {
        val limit = StateJournalRecord.LimitReached(null, 10_000, 12, JOURNAL_TIME_MS)
        assertEquals(12L, readRecords(openingRecord(seq = 5), changeRecord(6), limit).contents.highestSeq)
    }

    @Test
    fun `the highest number is at least the close's last number`() {
        assertEquals(20L, readRecords(openingRecord(seq = 5), changeRecord(6), closeRecord(lastSeq = 20)).contents.highestSeq)
        assertEquals(6L, readRecords(openingRecord(seq = 5), changeRecord(6), closeRecord(lastSeq = 3)).contents.highestSeq)
    }

    @Test
    fun `reading the same bytes twice gives equal results`() {
        val records = listOf(openingRecord(), changeRecord(6, attributes = mapOf("k" to "v")), closeRecord())
        val bytes = journalBytes(records)
        assertEquals(describe(read(bytes)), describe(read(bytes)))
    }
}
