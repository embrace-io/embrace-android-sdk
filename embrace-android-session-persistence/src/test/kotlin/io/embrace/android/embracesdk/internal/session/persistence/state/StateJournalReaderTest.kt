package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

internal class StateJournalReaderTest {

    private val undecodable = mutableListOf<Throwable>()
    private val reader = StateJournalReader(onUndecodable = { undecodable.add(it) })

    @Test
    fun `an empty file reads as absent`() {
        assertSame(StateJournalRead.Absent, read())
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `a version only file reads as absent`() {
        assertSame(StateJournalRead.Absent, read(StateJournalFormat.VERSION_FRAME))
    }

    @Test
    fun `a torn opening reads as absent`() {
        val opening = frame(opening())
        assertSame(StateJournalRead.Absent, read(StateJournalFormat.VERSION_FRAME, opening.copyOf(opening.size - 1)))
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `an unknown version is unread`() {
        val otherVersion = StateJournalFrames.ADAPTER.encode(StateJournalFrames(format_version = 2))
        assertSame(StateJournalRead.Unread, read(otherVersion, frame(opening())))
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `a missing version frame is unread`() {
        assertSame(StateJournalRead.Unread, read(frame(opening())))
    }

    @Test
    fun `a non opening first record is unread and untracked`() {
        assertSame(StateJournalRead.Unread, read(StateJournalFormat.VERSION_FRAME, frame(change(1))))
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `an undecodable first record is unread and tracked`() {
        assertSame(StateJournalRead.Unread, read(StateJournalFormat.VERSION_FRAME, BROKEN_RECORD))
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `a first frame whose framing cannot be followed is unread and tracked`() {
        assertSame(StateJournalRead.Unread, read(StateJournalFormat.VERSION_FRAME, UNFOLLOWABLE_FRAME_HEADER))
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `a later frame whose framing cannot be followed is tracked and marks a stop, and is no failed read`() {
        val read = read(StateJournalFormat.VERSION_FRAME, frame(opening()), frame(change(1)), UNFOLLOWABLE_FRAME_HEADER)

        val contents = (read as StateJournalRead.Read).contents
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertFalse(contents.readFailed)
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `an empty first record is unread and tracked`() {
        assertSame(StateJournalRead.Unread, read(StateJournalFormat.VERSION_FRAME, frameOf(StateJournalRecordProto())))
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `a read failure is unread`() {
        val failing = object : ForwardingSource(Buffer().write(StateJournalFormat.VERSION_FRAME)) {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("read failed")
        }
        assertSame(StateJournalRead.Unread, reader.read(failing.buffer()))
    }

    @Test
    fun `a read that fails part way through a later record keeps what came before and reads as a stop`() {
        val laterChange = frame(change(2))
        val written = Buffer()
            .write(StateJournalFormat.VERSION_FRAME)
            .write(frame(opening()))
            .write(frame(change(1)))
            .write(laterChange.copyOf(laterChange.size / 2))
        // the bytes run out part way through the record, and the next read fails rather than ending the file
        val failing = object : ForwardingSource(written) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                if (written.exhausted()) throw IOException("read failed") else super.read(sink, byteCount)
        }

        val contents = (reader.read(failing.buffer()) as StateJournalRead.Read).contents

        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertTrue(contents.readFailed)
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `reading stops at the close record`() {
        val contents = readContents(
            StateJournalFormat.VERSION_FRAME,
            frame(opening()),
            frame(change(1)),
            frame(StateJournalRecord.Limit(null, 500, 2, START_MS)),
            frame(close(2)),
            frame(change(3)),
            BROKEN_RECORD,
        )

        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertEquals(listOf<String?>(null), contents.limits.map { it.stateName })
        assertEquals(2L, contents.close?.lastSeq)
        assertFalse(contents.cutShort)
        assertFalse(contents.showsStop)
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `a torn last record keeps the earlier ones`() {
        val last = frame(change(2))
        val contents =
            readContents(StateJournalFormat.VERSION_FRAME, frame(opening()), frame(change(1)), last.copyOf(last.size - 2))

        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.cutShort)
        assertFalse(contents.showsStop)
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `an undecodable later record is tracked and marks a stop`() {
        val contents = readContents(
            StateJournalFormat.VERSION_FRAME,
            frame(opening()),
            frame(change(1)),
            BROKEN_RECORD,
            frame(change(2)),
        )

        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `a second opening is tracked and marks a stop`() {
        val contents =
            readContents(StateJournalFormat.VERSION_FRAME, frame(opening()), frame(change(1)), frame(opening()))

        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `an unknown frame tag is tracked and marks a stop`() {
        val unknownFrame = StateJournalFrames.ADAPTER.encode(StateJournalFrames(format_version = 1))
        val contents = readContents(StateJournalFormat.VERSION_FRAME, frame(opening()), unknownFrame, frame(change(1)))

        assertTrue(contents.changes.isEmpty())
        assertTrue(contents.showsStop)
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `an oversized declared length is tracked and marks a stop`() {
        val reader = StateJournalReader(onUndecodable = { undecodable.add(it) }, maxRecordBytes = SMALL_RECORD_LIMIT)
        val large = frame(change(2, value = "x".repeat(SMALL_RECORD_LIMIT.toInt())))
        val read = reader.read(source(StateJournalFormat.VERSION_FRAME, frame(opening()), frame(change(1)), large))

        val contents = (read as StateJournalRead.Read).contents
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertEquals(1, undecodable.size)
    }

    @Test
    fun `a repeated sequence number cuts the read and marks a stop`() {
        val contents = readContents(
            StateJournalFormat.VERSION_FRAME,
            frame(opening()),
            frame(change(1)),
            frame(change(2)),
            frame(change(2)),
            frame(change(3)),
        )

        assertEquals(listOf(1L, 2L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertTrue(undecodable.isEmpty())
    }

    @Test
    fun `a first change at the opening sequence cuts the read`() {
        val contents = readContents(StateJournalFormat.VERSION_FRAME, frame(opening(seq = 5)), frame(change(5)))

        assertTrue(contents.changes.isEmpty())
        assertTrue(contents.showsStop)
    }

    @Test
    fun `a stop record marks a stop`() {
        val contents =
            readContents(StateJournalFormat.VERSION_FRAME, frame(opening()), frame(change(1)), StateJournalFormat.STOP_FRAME)

        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.showsStop)
        assertTrue(contents.cutShort)
        assertNull(contents.close)
    }

    @Test
    fun `the file size cap ends the read without a stop`() {
        val head = StateJournalFormat.VERSION_FRAME + frame(opening()) + frame(change(1))
        val reader = StateJournalReader(onUndecodable = { undecodable.add(it) }, maxBytes = head.size.toLong())
        val read = reader.read(source(head, frame(change(2)), frame(close(2))))

        val contents = (read as StateJournalRead.Read).contents
        assertEquals(listOf(1L), contents.changes.map { it.seq })
        assertTrue(contents.cutShort)
        assertFalse(contents.showsStop)
    }

    @Test
    fun `every field of every record survives the round trip`() {
        val closeRecord = StateJournalRecord.Close(
            lastSeq = 9,
            refusedTotal = 4,
            states = listOf(
                StateJournalRecord.ClosedState("network", 3, 1, 100, StateEntry("network", "none", false), 9),
                StateJournalRecord.ClosedState("power", 0, 2, null, null, null),
            ),
            globalLimit = 500,
        )
        val contents = readContents(
            StateJournalFormat.VERSION_FRAME,
            frame(opening()),
            frame(StateJournalRecord.Change(1, START_MS + 1, "power", "low", true, mapOf("a" to "b"))),
            frame(StateJournalRecord.Limit("network", 100, 2, START_MS + 2)),
            frame(closeRecord),
        )

        val opening = contents.opening
        assertEquals(START_MS, opening.startTimeMs)
        assertEquals(OPENING_VALUES, opening.entries)
        assertEquals(mapOf("power" to 2), opening.notInSessionCounts)
        val change = contents.changes.single()
        assertEquals(
            listOf("power", "low", true, START_MS + 1, mapOf("a" to "b")),
            listOf(change.name, change.value, change.generated, change.timeMs, change.attributes),
        )
        val limit = contents.limits.single()
        assertEquals(listOf<Any?>("network", 100, 2L, START_MS + 2), listOf(limit.stateName, limit.limit, limit.seq, limit.timeMs))
        val close = checkNotNull(contents.close)
        assertEquals(listOf<Any?>(9L, 4, 500), listOf(close.lastSeq, close.refusedTotal, close.globalLimit))
        val network = close.states[0]
        assertEquals(listOf<Any?>("network", 3, 1, 100, StateEntry("network", "none", false), 9L), network.fields())
        assertEquals(listOf<Any?>("power", 0, 2, null, null, null), close.states[1].fields())
    }

    private fun StateJournalRecord.ClosedState.fields() = listOf(name, refused, drops, ownLimit, finalValue, finalSeq)

    private fun read(vararg parts: ByteArray): StateJournalRead = reader.read(source(*parts))

    private fun readContents(vararg parts: ByteArray): StateJournalContents = (read(*parts) as StateJournalRead.Read).contents

    private fun source(vararg parts: ByteArray): BufferedSource = Buffer().apply { parts.forEach { write(it) } }

    private fun frame(record: StateJournalRecord): ByteArray = frameOf(record.toProto())

    private fun frameOf(record: StateJournalRecordProto): ByteArray = StateJournalFormat.frame(record)

    private companion object {
        const val START_MS = 1_700_000_000_000L

        // field 2 with wire type 7, which protobuf does not have
        val UNFOLLOWABLE_FRAME_HEADER = byteArrayOf(0x17)

        // above an opening of a few states and its process identifier, below one of ten states
        const val SMALL_RECORD_LIMIT = 96L

        /** A record frame whose bytes declare a field longer than the record holds. */
        val BROKEN_RECORD = byteArrayOf(0x12, 0x03, 0x0A, 0x05, 0x01)

        val OPENING_VALUES = listOf(StateEntry("network", "wifi", false), StateEntry("power", "normal", true))

        fun opening(seq: Long = 0) = StateJournalRecord.Opening("test-process", seq, START_MS, OPENING_VALUES, mapOf("power" to 2))

        fun change(seq: Long, value: String = "cell") =
            StateJournalRecord.Change(seq, START_MS + seq, "network", value, false, emptyMap())

        fun close(lastSeq: Long) = StateJournalRecord.Close(lastSeq, 0, emptyList(), null)
    }
}
