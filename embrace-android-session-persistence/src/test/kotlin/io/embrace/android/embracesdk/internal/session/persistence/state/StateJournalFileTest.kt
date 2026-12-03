package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.state.journal.StateChangeCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import okio.Buffer
import okio.ForwardingSource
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
import java.io.IOException

/**
 * The state journal as a real file in a session part's directory: what its writer leaves there, and what its reader
 * makes of a file that is whole, cut short, or wrong.
 */
internal class StateJournalFileTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var target: SessionPartWriteTarget
    private lateinit var reconstruction: SessionReconstructionService

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        target = SessionPartWriteTarget(lazyOf(sessionsDir), FakeClock()) { PART }
        reconstruction = SessionReconstructionService(lazyOf(sessionsDir), errorHandler)
        File(sessionsDir, PART.dirName).mkdirs()
    }

    @Test
    fun `all record types round-trip through the file`() {
        val writer = StateJournalWriter(target, errorHandler)
        val limit = StateJournalRecord.LimitReached("network", 2, 44, 1_010)
        val limitOnAll = StateJournalRecord.LimitReached(null, 10_000, 45, 1_011)
        listOf(OPENING, change(41), change(43, generated = true, attributes = listOf("k", "v")), limit, limitOnAll, CLOSE)
            .forEach { assertTrue(writer.append(it)) }
        writer.close()

        val journal = read()
        with(journal.opening) {
            assertEquals("process-1", processIdentifier)
            assertEquals(40L, sequence)
            assertEquals(1_000L, partStartTimeMs)
            assertEquals(listOf(StateValue("network", "wifi", false), StateValue("screen-automatic", "Initializing", true)), values)
            assertEquals(listOf(StateChangeCount("network", 3)), notInSessionCounts)
        }
        assertEquals(listOf(41L, 43L), journal.changes.map { it.sequence })
        with(journal.changes[1]) {
            assertEquals(1_043L, timestampMs)
            assertEquals("network", name)
            assertEquals("value-43", value)
            assertTrue(generated)
            assertEquals(listOf("k", "v"), attributes)
        }
        assertEquals(listOf("network", null), journal.limits.map { it.name })
        assertEquals(listOf(2, 10_000), journal.limits.map { it.limit })
        assertEquals(listOf(44L, 45L), journal.limits.map { it.sequence })
        assertEquals(1_010L, journal.limits[0].timestampMs)
        with(checkNotNull(journal.close)) {
            assertEquals(46L, sequence)
            assertEquals(3, refusedChanges)
            assertEquals(10_000, globalLimit)
            assertEquals(listOf(TALLY, StateTally("power", 0, 5, null, null, null)), tallies)
        }
        assertFalse(journal.stopShown)
        assertTrue(journal.dropped.isEmpty())
        assertFalse(journal.readFailed)
        // the highest of where it opened, its last listed change, the changes its limits refused and its close
        assertEquals(46L, journal.highestSequence)
        assertNoSdkErrors()
    }

    @Test
    fun `append writes exactly one trailing record`() {
        val writer = StateJournalWriter(target, errorHandler)
        writer.append(OPENING)
        val sizes = ArrayList<Long>()
        var before = journalFile().readBytes()
        listOf(1L, 2L, 1_000L, 1_001L).forEach { sequence ->
            writer.append(change(sequence, value = "same", timestampMs = 5))
            val after = journalFile().readBytes()
            assertArrayEquals(before, after.copyOf(before.size))
            sizes += (after.size - before.size).toLong()
            before = after
        }
        // record size depends only on its content and the varint width of its sequence
        assertEquals(sizes[0], sizes[1])
        assertEquals(sizes[2], sizes[3])
        assertEquals(1L, sizes[2] - sizes[0])
    }

    @Test
    fun `truncation at any offset of the last record preserves earlier records silently`() {
        val writer = StateJournalWriter(target, errorHandler)
        listOf(OPENING, change(41), change(42)).forEach { writer.append(it) }
        val beforeLast = journalFile().length().toInt()
        writer.append(change(43, attributes = listOf("k", "v")))
        writer.close()
        val whole = journalFile().readBytes()

        for (length in beforeLast until whole.size) {
            journalFile().writeBytes(whole.copyOf(length))
            val journal = read()
            assertEquals("cut at $length", listOf(41L, 42L), journal.changes.map { it.sequence })
            assertNull(journal.close)
            // truncation by process death is not a stop marker
            assertFalse(journal.stopShown)
            assertTrue(journal.dropped.isEmpty())
            assertFalse(journal.readFailed)
            assertEquals(42L, journal.highestSequence)
        }
        assertNoSdkErrors()
    }

    @Test
    fun `file truncated inside the first record reads as absent`() {
        assertSame(StateJournalRead.NoJournal, readOutcome())

        val writer = StateJournalWriter(target, errorHandler)
        writer.append(OPENING)
        writer.close()
        val whole = journalFile().readBytes()
        for (length in 0 until whole.size) {
            journalFile().writeBytes(whole.copyOf(length))
            assertSame("cut at $length", StateJournalRead.NoJournal, readOutcome())
        }
        journalFile().writeBytes(whole)
        assertTrue(readOutcome() is StateJournalRead.Read)
        assertNoSdkErrors()
    }

    @Test
    fun `unusable journals report a decode failure only for a complete corrupt first record`() {
        val unreadWithoutFailure = mapOf(
            "another version" to header(version = 2) + frame(OPENING),
            "no version" to frame(OPENING),
            "first record is not an opening" to header() + frame(change(41)),
            "a directory in the journal's place" to null,
        )
        unreadWithoutFailure.forEach { (case, bytes) ->
            if (bytes == null) {
                journalFile().delete()
                journalFile().mkdirs()
            } else {
                journalFile().writeBytes(bytes)
            }
            val outcome = readOutcome()
            assertTrue(case, outcome is StateJournalRead.Unread)
            assertNull(case, (outcome as StateJournalRead.Unread).undecodable)
            journalFile().deleteRecursively()
        }

        val undecodable = UNDECODABLE_RECORDS + FOREIGN_FRAMES + UNFOLLOWABLE_BYTES + mapOf(
            "a record longer than one may be" to frame(OPENING),
        )
        undecodable.forEach { (case, first) ->
            // what follows shows that the fault is not taken for the end of the file
            val bytes = header() + first + frame(change(41))
            val outcome = if (case.startsWith("a record longer")) {
                // only a reader with a lower limit than the real one finds this record too long
                StateJournalReader(Buffer().write(bytes), MAX_PART_FILE_BYTES, 4L).read()
            } else {
                journalFile().writeBytes(bytes)
                readOutcome()
            }
            assertTrue(case, outcome is StateJournalRead.Unread)
            assertNotNull(case, (outcome as StateJournalRead.Unread).undecodable)
        }
    }

    @Test
    fun `complete later record that cannot be decoded is skipped on its own`() {
        val faults = UNDECODABLE_RECORDS + mapOf("a second opening" to frame(OPENING))
        faults.forEach { (case, fault) ->
            val journal = read(START + fault + frame(change(42)) + frame(CLOSE))
            assertEquals(case, listOf(41L, 42L), journal.changes.map { it.sequence })
            assertEquals(case, listOf(DroppedStateRecord.Kind.UNDECODABLE), journal.dropped.map { it.kind })
            assertNotNull(case, journal.close)
            assertFalse(case, journal.stopShown)
            assertFalse(case, journal.readFailed)
        }
    }

    @Test
    fun `complete later frame that is not a record is skipped on its own`() {
        FOREIGN_FRAMES.forEach { (case, fault) ->
            val journal = read(START + fault + frame(change(42)) + frame(CLOSE))
            assertEquals(case, listOf(41L, 42L), journal.changes.map { it.sequence })
            assertEquals(case, listOf(DroppedStateRecord.Kind.UNKNOWN_FRAME), journal.dropped.map { it.kind })
            assertNotNull(case, journal.close)
            assertFalse(case, journal.stopShown)
            assertFalse(case, journal.readFailed)
        }
    }

    @Test
    fun `change numbered at or below the last one kept is skipped on its own`() {
        with(read(START + frame(change(41)) + frame(change(40)) + frame(change(45)) + frame(change(43)) + frame(change(46)))) {
            // 43 is compared with 45, the last change kept, and not with the 40 before it that was passed over
            assertEquals(listOf(41L, 45L, 46L), changes.map { it.sequence })
            assertEquals(List(3) { DroppedStateRecord.Kind.OUT_OF_ORDER }, dropped.map { it.kind })
            assertFalse(stopShown)
            assertFalse(readFailed)
            assertEquals(46L, highestSequence)
        }

        // the first change has to be numbered above where the journal opened
        with(read(header() + frame(OPENING) + frame(change(40)) + frame(change(41)))) {
            assertEquals(listOf(41L), changes.map { it.sequence })
            assertEquals(listOf(DroppedStateRecord.Kind.OUT_OF_ORDER), dropped.map { it.kind })
        }
    }

    @Test
    fun `skipped records of different kinds are all reported in file order`() {
        val bytes = START +
            FOREIGN_FRAMES.getValue("a varint frame") +
            frame(change(41)) +
            UNDECODABLE_RECORDS.getValue("bytes that are not a record") +
            frame(change(42))
        val journal = read(bytes)
        assertEquals(listOf(41L, 42L), journal.changes.map { it.sequence })
        assertEquals(
            listOf(
                DroppedStateRecord.Kind.UNKNOWN_FRAME,
                DroppedStateRecord.Kind.OUT_OF_ORDER,
                DroppedStateRecord.Kind.UNDECODABLE,
            ),
            journal.dropped.map { it.kind },
        )
        assertEquals(
            listOf(
                SdkErrorType.StateJournalFrameUnknown,
                SdkErrorType.StateJournalChangeOutOfOrder,
                SdkErrorType.StateJournalRecordUndecodable,
            ),
            journal.dropped.map { it.kind.errorType },
        )
    }

    @Test
    fun `undecodable close, limit or stop record leaves the journal as if it were absent`() {
        val limit = StateJournalRecord.LimitReached("network", 1, 42, 1_042)
        with(read(START + garbled(frame(limit)) + frame(change(43)) + garbled(frame(CLOSE)))) {
            assertEquals(listOf(41L, 43L), changes.map { it.sequence })
            assertTrue(limits.isEmpty())
            assertNull(close)
            assertFalse(stopShown)
            assertEquals(List(2) { DroppedStateRecord.Kind.UNDECODABLE }, dropped.map { it.kind })
            // with the limit record gone nothing says a later value was kept out, so no state is named stale
            assertTrue(checkNotNull(lastListedState()).staleNames.isEmpty())
        }
        with(read(START + garbled(frame(StateJournalRecord.Stop)))) {
            assertFalse(stopShown)
            assertEquals(listOf(DroppedStateRecord.Kind.UNDECODABLE), dropped.map { it.kind })
            assertTrue(checkNotNull(lastListedState()).staleNames.isEmpty())
        }
    }

    @Test
    fun `stop record and close record each end the read`() {
        with(read(START + frame(StateJournalRecord.Stop) + frame(change(42)))) {
            assertEquals(listOf(41L), changes.map { it.sequence })
            assertTrue(stopShown)
            assertFalse(readFailed)
            assertTrue(dropped.isEmpty())
            assertEquals(listOf("network", "screen-automatic"), checkNotNull(lastListedState()).staleNames)
        }
        // whatever follows a close is ignored, faults included
        with(read(START + frame(CLOSE) + UNDECODABLE_RECORDS.getValue("bytes that are not a record") + frame(change(47)))) {
            assertNotNull(close)
            assertFalse(stopShown)
            assertTrue(dropped.isEmpty())
            assertEquals(listOf(41L), changes.map { it.sequence })
        }
    }

    @Test
    fun `bytes that give no frame end stop the read as a failed read does`() {
        UNFOLLOWABLE_BYTES.forEach { (case, fault) ->
            val journal = read(START + fault + frame(change(42)) + frame(CLOSE))
            assertEquals(case, listOf(41L), journal.changes.map { it.sequence })
            assertEquals(case, listOf(DroppedStateRecord.Kind.UNDECODABLE), journal.dropped.map { it.kind })
            assertTrue(case, journal.readFailed)
            assertTrue(case, journal.stopShown)
            assertNull(case, journal.close)
        }
    }

    @Test
    fun `frame header cut off by the end of the file ends the read quietly`() {
        val tornHeaders = mapOf(
            "a tag and no length" to byteArrayOf(0x12),
            "a length with no last byte" to byteArrayOf(0x12, 0x85.toByte()),
            "a tag with no last byte" to byteArrayOf(0x92.toByte()),
            "a varint frame with no value" to byteArrayOf(0x38),
        )
        tornHeaders.forEach { (case, torn) ->
            val journal = read(START + torn)
            assertEquals(case, listOf(41L), journal.changes.map { it.sequence })
            assertTrue(case, journal.dropped.isEmpty())
            assertFalse(case, journal.stopShown)
            assertFalse(case, journal.readFailed)
        }
    }

    @Test
    fun `writer and reader measure a record's size with its framing`() {
        val large = frame(change(42, value = "v".repeat(200)))
        val bytes = START + large + frame(change(43))

        val atLimit = decode(bytes, maxRecordBytes = large.size.toLong())
        assertEquals(listOf(41L, 42L, 43L), atLimit.changes.map { it.sequence })
        assertTrue(atLimit.dropped.isEmpty())

        // one byte under the frame's size is still more than the record inside the frame takes
        val underLimit = decode(bytes, maxRecordBytes = large.size - 1L)
        assertEquals(listOf(41L, 43L), underLimit.changes.map { it.sequence })
        assertEquals(listOf(DroppedStateRecord.Kind.UNDECODABLE), underLimit.dropped.map { it.kind })
        assertFalse(underLimit.stopShown)

        val fits = StateJournalWriter(target, errorHandler, maxRecordBytes = large.size.toLong())
        assertTrue(fits.append(OPENING))
        assertTrue(fits.append(change(42, value = "v".repeat(200))))
        fits.close()
        journalFile().delete()
        val tooLarge = StateJournalWriter(target, errorHandler, maxRecordBytes = large.size - 1L)
        assertTrue(tooLarge.append(OPENING))
        assertFalse(tooLarge.append(change(42, value = "v".repeat(200))))
        assertTrue(tooLarge.stopped)
        assertNoSdkErrors()
    }

    @Test
    fun `oversized record that the file does not hold in full ends the read quietly`() {
        val large = frame(change(42, value = "v".repeat(200)))
        val cases = mapOf(
            "the file ends inside the record" to large.copyOf(large.size - 5),
            "a length no file could hold" to byteArrayOf(0x12, -1, -1, -1, -1, 0x7F, 0x01, 0x02),
        )
        cases.forEach { (case, last) ->
            val journal = decode(START + last, maxRecordBytes = large.size - 1L)
            assertEquals(case, listOf(41L), journal.changes.map { it.sequence })
            assertTrue(case, journal.dropped.isEmpty())
            assertFalse(case, journal.stopShown)
            assertFalse(case, journal.readFailed)
        }

        // as the first record it leaves no journal, as any first record that the file ends inside does
        val first = StateJournalReader(Buffer().write(header() + large.copyOf(large.size - 5)), MAX_PART_FILE_BYTES, 4L).read()
        assertSame(StateJournalRead.NoJournal, first)
    }

    @Test
    fun `record over the real limit in a real file is skipped, or ends the read where the file ends inside it`() {
        val limit = MAX_RECORD_BYTES.toInt()
        // the value that makes a change's frame exactly as large as one record may be
        val valueLength = (limit - FRAME_OVERHEAD_SEARCHED..limit).first {
            frame(change(42, value = "v".repeat(it))).size == limit
        }
        val atLimit = frame(change(42, value = "v".repeat(valueLength)))
        val overLimit = frame(change(42, value = "v".repeat(valueLength + 1)))

        assertEquals(listOf(41L, 42L, 43L), read(START + atLimit + frame(change(43))).changes.map { it.sequence })
        with(read(START + overLimit + frame(change(43)) + frame(CLOSE))) {
            assertEquals(listOf(41L, 43L), changes.map { it.sequence })
            assertEquals(listOf(DroppedStateRecord.Kind.UNDECODABLE), dropped.map { it.kind })
            assertNotNull(close)
            assertFalse(stopShown)
        }
        with(read(START + overLimit.copyOf(overLimit.size - 5))) {
            assertEquals(listOf(41L), changes.map { it.sequence })
            assertTrue(dropped.isEmpty())
            assertFalse(stopShown)
            assertFalse(readFailed)
        }
        assertNoSdkErrors()
    }

    @Test
    fun `frame that is passed over is never held in memory`() {
        val large = ByteArray(LARGE_FRAME_BYTES)
        val frames = mapOf(
            "a record over the limit" to lengthDelimitedFrame(RECORD_TAG_BYTE, large),
            "a frame that is not a record" to lengthDelimitedFrame(FOREIGN_TAG_BYTE, large),
        )
        frames.forEach { (case, frame) ->
            val source = BufferWatchingSource(START + frame + frame(change(43)))
            val read = StateJournalReader(source.buffer(), MAX_PART_FILE_BYTES, MAX_RECORD_BYTES).read()
            assertEquals(case, listOf(41L, 43L), (read as StateJournalRead.Read).journal.changes.map { it.sequence })
            assertTrue("$case: ${source.mostBuffered} bytes buffered", source.mostBuffered < MAX_RECORD_BYTES)
        }
    }

    @Test
    fun `version frame counts toward the file size limit`() {
        // room for everything but the last two bytes, which is what the version takes
        val bytes = START + frame(change(42))
        assertEquals(listOf(41L, 42L), decode(bytes, maxBytes = bytes.size.toLong()).changes.map { it.sequence })
        assertEquals(listOf(41L), decode(bytes, maxBytes = bytes.size - 1L).changes.map { it.sequence })
    }

    @Test
    fun `thirteen megabyte journal yields the twelve changes that fit under the part file cap`() {
        // each frame is just under a megabyte, so twelve fit in what a part's file may hold and the thirteenth does not
        val frames = (42L..54L).map { frame(change(it, value = "v".repeat(NEAR_MEGABYTE))) }
        val bytes = frames.fold(START) { file, frame -> file + frame } + frame(CLOSE)
        assertTrue(bytes.size > MAX_PART_FILE_BYTES)

        val journal = read(bytes)
        assertEquals((41L..53L).toList(), journal.changes.map { it.sequence })
        assertNull(journal.close)
        assertTrue(journal.dropped.isEmpty())
        assertFalse(journal.stopShown)
        assertFalse(journal.readFailed)
        assertNoSdkErrors()
    }

    @Test
    fun `limit records and a close are kept whatever their place or number`() {
        val limit = StateJournalRecord.LimitReached("network", 1, 44, 1_044)
        val earlyClose = StateJournalRecord.Close(42, 0, null, emptyList())
        val journal = read(START + frame(limit) + frame(change(45)) + frame(limit) + frame(earlyClose))

        assertEquals(listOf(41L, 45L), journal.changes.map { it.sequence })
        // the same limit twice, the second after a change that came later than the one it kept out
        assertEquals(listOf(44L, 44L), journal.limits.map { it.sequence })
        // a close whose number is behind the journal's last listed change
        assertEquals(42L, checkNotNull(journal.close).sequence)
        assertTrue(journal.dropped.isEmpty())
        assertEquals(45L, journal.highestSequence)
    }

    @Test
    fun `nothing past the file size limit is read`() {
        val limit = (START + frame(change(42))).size + 3L
        val journal = decode(START + frame(change(42)) + frame(change(43)) + frame(CLOSE), maxBytes = limit)
        assertEquals(listOf(41L, 42L), journal.changes.map { it.sequence })
        assertNull(journal.close)
        assertTrue(journal.dropped.isEmpty())
        assertFalse(journal.stopShown)
    }

    @Test
    fun `io errors are distinguished from end of file`() {
        val firstRecord = header().size + 3
        val laterRecord = (header() + frame(OPENING) + frame(change(41))).size + 3
        val bytes = header() + frame(OPENING) + frame(change(41)) + frame(change(42))

        val first = StateJournalReader(FailingSource(bytes, firstRecord).buffer(), MAX_PART_FILE_BYTES, MAX_RECORD_BYTES).read()
        assertTrue(first is StateJournalRead.Unread)
        assertNull((first as StateJournalRead.Unread).undecodable)

        // the error can come while a frame's header is looked at, or while its record is read
        listOf(laterRecord - 3, laterRecord).forEach { failAt ->
            val later = StateJournalReader(FailingSource(bytes, failAt).buffer(), MAX_PART_FILE_BYTES, MAX_RECORD_BYTES).read()
            val journal = (later as StateJournalRead.Read).journal
            assertEquals(listOf(41L), journal.changes.map { it.sequence })
            assertTrue(journal.readFailed)
            assertTrue(journal.stopShown)
            assertTrue(journal.dropped.isEmpty())
        }
    }

    @Test
    fun `oversize append halts the writer and appends a stop record`() {
        val opening = frame(OPENING).size + header().size
        val stop = frame(StateJournalRecord.Stop).size
        val small = frame(change(41)).size
        // room for the opening, one change and the record that says the writer stopped, and no more
        val limited = StateJournalWriter(target, errorHandler, maxBytes = (opening + small + stop).toLong())
        assertTrue(limited.append(OPENING))
        assertTrue(limited.append(change(41)))
        assertFalse(limited.stopped)
        assertFalse(limited.append(change(42)))
        assertTrue(limited.stopped)
        // refused for good, also where a record would fit
        assertFalse(limited.append(change(43)))
        assertEquals((opening + small + stop).toLong(), journalFile().length())
        with(read()) {
            assertEquals(listOf(41L), changes.map { it.sequence })
            assertTrue(stopShown)
            assertNull(close)
        }

        journalFile().delete()
        val recordLimited = StateJournalWriter(target, errorHandler, maxRecordBytes = 40)
        assertTrue(recordLimited.append(OPENING.copy(values = emptyList(), counts = emptyList())))
        assertFalse(recordLimited.append(change(41, value = "v".repeat(64))))
        assertTrue(read().stopShown)

        // an opening that cannot be written leaves nothing at all, not even a stop
        journalFile().delete()
        val neverStarts = StateJournalWriter(target, errorHandler, maxRecordBytes = 4)
        assertFalse(neverStarts.append(OPENING))
        assertTrue(neverStarts.stopped)
        assertFalse(journalFile().exists())
        assertNoSdkErrors()
    }

    @Test
    fun `partial write is rolled back and reported`() {
        val failing = FailingJournalFile(journalFile(), failOnAppend = 3)
        val writer = StateJournalWriter(target, errorHandler, openFile = { failing })
        assertTrue(writer.append(OPENING))
        assertTrue(writer.append(change(41)))
        assertFalse(writer.append(change(42)))
        assertTrue(writer.stopped)
        with(read()) {
            assertEquals(listOf(41L), changes.map { it.sequence })
            assertTrue(stopShown)
        }
        assertEquals(listOf(SdkErrorType.StateJournalWriteFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })

        // if truncation also fails nothing else is written, and the file looks like one left by a kill
        journalFile().delete()
        val uncut = FailingJournalFile(journalFile(), failOnAppend = 2, failTruncate = true)
        val second = StateJournalWriter(target, errorHandler, openFile = { uncut })
        assertTrue(second.append(OPENING))
        assertFalse(second.append(change(41)))
        with(read()) {
            assertTrue(changes.isEmpty())
            assertFalse(stopShown)
        }

        // a failed opening leaves an empty file, which is no journal
        journalFile().delete()
        val third =
            StateJournalWriter(target, errorHandler, openFile = { FailingJournalFile(journalFile(), failOnAppend = 1) })
        assertFalse(third.append(OPENING))
        assertEquals(0L, journalFile().length())
        assertSame(StateJournalRead.NoJournal, readOutcome())
    }

    @Test
    fun `missing part directory yields no file and no extra error`() {
        File(sessionsDir, PART.dirName).deleteRecursively()
        val writer = StateJournalWriter(target, errorHandler)
        assertFalse(writer.append(OPENING))
        assertTrue(writer.stopped)
        assertFalse(target.failed)
        assertNoSdkErrors()
        assertSame(StateJournalRead.NoJournal, readOutcome())
    }

    private fun readOutcome(): StateJournalRead = reconstruction.readStateJournal(PART)

    private fun read(): DecodedStateJournal = (readOutcome() as StateJournalRead.Read).journal

    private fun read(bytes: ByteArray): DecodedStateJournal {
        journalFile().writeBytes(bytes)
        return read()
    }

    /** What a reader held to [maxBytes] for the file and [maxRecordBytes] for one record makes of [bytes]. */
    private fun decode(
        bytes: ByteArray,
        maxBytes: Long = MAX_PART_FILE_BYTES,
        maxRecordBytes: Long = MAX_RECORD_BYTES,
    ): DecodedStateJournal {
        val read = StateJournalReader(Buffer().write(bytes), maxBytes, maxRecordBytes).read()
        return (read as StateJournalRead.Read).journal
    }

    private fun journalFile(): File = File(File(sessionsDir, PART.dirName), "state_journal.pb")

    private fun assertNoSdkErrors() = assertTrue(errorHandler.sdkErrorMessages.toString(), errorHandler.sdkErrorMessages.isEmpty())

    /** [frame] with its header kept and every byte of its record replaced, so that it is whole and decodes to nothing. */
    private fun garbled(frame: ByteArray): ByteArray = frame.copyOf(2) + ByteArray(frame.size - 2) { -1 }

    private fun StateJournalRecord.Opening.copy(values: List<StateValue>, counts: List<StateChangeCount>) =
        StateJournalRecord.Opening(processIdentifier, sequence, partStartTimeMs, values, counts)

    /**
     * Hands out [bytes] and notes the most that the reader it feeds ever held in its buffer.
     */
    private class BufferWatchingSource(bytes: ByteArray) : ForwardingSource(bytes.inputStream().source()) {
        var mostBuffered = 0L
            private set

        override fun read(sink: Buffer, byteCount: Long): Long =
            super.read(sink, byteCount).also { mostBuffered = maxOf(mostBuffered, sink.size) }
    }

    /**
     * Fails the read with an error once [failAt] bytes have been handed out.
     */
    private class FailingSource(
        bytes: ByteArray,
        private val failAt: Int,
    ) : ForwardingSource(bytes.inputStream().source()) {
        private var handedOut = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (handedOut >= failAt) {
                throw IOException("read failed")
            }
            return super.read(sink, minOf(byteCount, failAt - handedOut)).also { if (it > 0) handedOut += it }
        }
    }

    /**
     * Writes to a real file, but on append number [failOnAppend] writes only the start of the bytes and then fails.
     */
    private class FailingJournalFile(
        file: File,
        private val failOnAppend: Int,
        private val failTruncate: Boolean = false,
    ) : StateJournalFile {
        private val delegate = AppendingStateJournalFile(file)
        private var appends = 0

        override fun append(bytes: ByteArray) {
            if (++appends == failOnAppend) {
                delegate.append(bytes.copyOf(bytes.size / 2))
                throw IOException("disk full")
            }
            delegate.append(bytes)
        }

        override fun truncate(size: Long) {
            if (failTruncate) {
                throw IOException("cannot truncate")
            }
            delegate.truncate(size)
        }

        override fun close() = delegate.close()
    }

    private companion object {
        val PART = SessionPartDirectory(
            timestamp = 1726739283136L,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        val OPENING = StateJournalRecord.Opening(
            processIdentifier = "process-1",
            sequence = 40,
            partStartTimeMs = 1_000,
            values = listOf(StateValue("network", "wifi", false), StateValue("screen-automatic", "Initializing", true)),
            notInSessionCounts = listOf(StateChangeCount("network", 3)),
        )
        val TALLY = StateTally("network", 3, 1, 2, StateValue("network", "none", false), 46)
        val CLOSE = StateJournalRecord.Close(46, 3, 10_000, listOf(TALLY, StateTally("power", 0, 5, null, null, null)))

        /** A journal as far as its first change, numbered 41. */
        val START: ByteArray = header() + frame(OPENING) + frame(change(41))

        /** Frames laid out as records, each whole, that hold no record this SDK knows. */
        val UNDECODABLE_RECORDS: Map<String, ByteArray> = mapOf(
            "bytes that are not a record" to frame(byteArrayOf(0x0A, 0x7F, 0x01)),
            "an unrecognized record type" to frame(ByteArray(0)),
        )

        /** Whole frames that are not laid out as records. */
        val FOREIGN_FRAMES: Map<String, ByteArray> = mapOf(
            "a varint frame" to byteArrayOf(0x38, 0x01),
            "a 64-bit frame" to byteArrayOf(0x39) + ByteArray(8),
            "a 32-bit frame" to byteArrayOf(0x3D) + ByteArray(4),
            "a length-delimited frame under another tag" to byteArrayOf(0x3A, 0x02, 0x01, 0x02),
            "a second version frame" to header(),
            "a varint under the tag records have" to byteArrayOf(0x10, 0x05),
        )

        /** Bytes that start a frame and do not say where the frame ends. */
        val UNFOLLOWABLE_BYTES: Map<String, ByteArray> = mapOf(
            "a group start" to byteArrayOf(0x3B),
            "a group end" to byteArrayOf(0x3C),
            "an encoding protobuf does not have" to byteArrayOf(0x3E),
            "a zero tag" to byteArrayOf(0x00, 0x01),
            "a tag that never ends" to ByteArray(11) { -1 },
            "a length that never ends" to byteArrayOf(0x12) + ByteArray(11) { -1 },
        )

        fun header(version: Int = 1): ByteArray = StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = version))

        fun frame(record: StateJournalRecord): ByteArray =
            StateJournalProto.ADAPTER.encode(StateJournalProto(records = listOf(record.toProto())))

        /** A frame laid out as a record whose content is [record], whatever that is. */
        fun frame(record: ByteArray): ByteArray = byteArrayOf(0x12, record.size.toByte()) + record

        /** A length-delimited frame under [tagByte] that holds [content], of any length. */
        fun lengthDelimitedFrame(tagByte: Byte, content: ByteArray): ByteArray {
            val length = Buffer()
            var rest = content.size
            while (rest >= 0x80) {
                length.writeByte((rest and 0x7F) or 0x80)
                rest = rest ushr 7
            }
            length.writeByte(rest)
            return byteArrayOf(tagByte) + length.readByteArray() + content
        }

        // field 2, which is a record, and field 7, which is nothing, each with a length-delimited payload
        const val RECORD_TAG_BYTE: Byte = 0x12
        const val FOREIGN_TAG_BYTE: Byte = 0x3A

        // more than a change's frame holds beside its value
        const val FRAME_OVERHEAD_SEARCHED = 64

        // several times the most one record may take
        const val LARGE_FRAME_BYTES = 5 * 1024 * 1024

        // a value that leaves a change's frame a little under the megabyte one record may take
        const val NEAR_MEGABYTE = 1_000_000

        fun change(
            sequence: Long,
            value: String = "value-$sequence",
            generated: Boolean = false,
            attributes: List<String> = emptyList(),
            timestampMs: Long = 1_000 + sequence,
        ) = StateJournalRecord.Change(sequence, timestampMs, "network", value, generated, attributes)
    }
}
