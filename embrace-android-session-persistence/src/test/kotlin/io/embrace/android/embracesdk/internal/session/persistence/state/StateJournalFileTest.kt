package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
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
        assertNull(journal.undecodable)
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
            assertNull(journal.undecodable)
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

        val undecodable = mapOf(
            "bytes that are not a record" to header() + frame(byteArrayOf(0x0A, 0x7F, 0x01)),
            "an unrecognized record type" to header() + frame(ByteArray(0)),
            "a frame that is not a record" to header() + byteArrayOf(0x38, 0x01),
            "a record longer than one may be" to header() + frame(OPENING),
        )
        undecodable.forEach { (case, bytes) ->
            val maxRecordBytes = if (case.startsWith("a record longer")) 4L else Long.MAX_VALUE
            val outcome = StateJournalReader(Buffer().write(bytes), Long.MAX_VALUE, maxRecordBytes).read()
            assertTrue(case, outcome is StateJournalRead.Unread)
            assertNotNull(case, (outcome as StateJournalRead.Unread).undecodable)
        }
    }

    @Test
    fun `corrupt later record truncates the result and sets the stopped flag`() {
        val start = header() + frame(OPENING) + frame(change(41))
        val faults = mapOf(
            "bytes that are not a record" to frame(byteArrayOf(0x0A, 0x7F, 0x01)),
            "an unrecognized record type" to frame(ByteArray(0)),
            "a frame that is not a record" to byteArrayOf(0x38, 0x01),
            "a second opening" to frame(OPENING),
        )
        faults.forEach { (case, fault) ->
            val journal = read(start + fault + frame(change(42)))
            assertEquals(case, listOf(41L), journal.changes.map { it.sequence })
            assertTrue(case, journal.stopShown)
            assertNotNull(case, journal.undecodable)
            assertFalse(case, journal.readFailed)
            assertNull(case, journal.close)
        }

        // a stop record, and a change whose number does not go up, are not failures to decode
        listOf(frame(StateJournalRecord.Stop), frame(change(41)), frame(change(40))).forEach { fault ->
            val journal = read(start + fault + frame(change(42)))
            assertEquals(listOf(41L), journal.changes.map { it.sequence })
            assertTrue(journal.stopShown)
            assertNull(journal.undecodable)
        }

        // the first change has to be above where the journal opened, and whatever follows a close is ignored
        assertTrue(read(header() + frame(OPENING) + frame(change(40))).stopShown)
        val closed = read(start + frame(CLOSE) + frame(byteArrayOf(0x0A, 0x7F, 0x01)) + frame(change(47)))
        assertNotNull(closed.close)
        assertFalse(closed.stopShown)
        assertNull(closed.undecodable)
        assertEquals(listOf(41L), closed.changes.map { it.sequence })
    }

    @Test
    fun `io errors are distinguished from end of file`() {
        val firstRecord = header().size + 3
        val laterRecord = (header() + frame(OPENING) + frame(change(41))).size + 3
        val bytes = header() + frame(OPENING) + frame(change(41)) + frame(change(42))

        val first = StateJournalReader(FailingSource(bytes, firstRecord).buffer(), Long.MAX_VALUE, Long.MAX_VALUE).read()
        assertTrue(first is StateJournalRead.Unread)
        assertNull((first as StateJournalRead.Unread).undecodable)

        val later = StateJournalReader(FailingSource(bytes, laterRecord).buffer(), Long.MAX_VALUE, Long.MAX_VALUE).read()
        val journal = (later as StateJournalRead.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.sequence })
        assertTrue(journal.readFailed)
        assertTrue(journal.stopShown)
        assertNull(journal.undecodable)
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

    private fun journalFile(): File = File(File(sessionsDir, PART.dirName), "state_journal.pb")

    private fun assertNoSdkErrors() = assertTrue(errorHandler.sdkErrorMessages.toString(), errorHandler.sdkErrorMessages.isEmpty())

    private fun header(version: Int = 1): ByteArray = StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = version))

    private fun frame(record: StateJournalRecord): ByteArray =
        StateJournalProto.ADAPTER.encode(StateJournalProto(records = listOf(record.toProto())))

    /** A frame laid out as a record whose content is [record], whatever that is. */
    private fun frame(record: ByteArray): ByteArray = byteArrayOf(0x12, record.size.toByte()) + record

    private fun change(
        sequence: Long,
        value: String = "value-$sequence",
        generated: Boolean = false,
        attributes: List<String> = emptyList(),
        timestampMs: Long = 1_000 + sequence,
    ) = StateJournalRecord.Change(sequence, timestampMs, "network", value, generated, attributes)

    private fun StateJournalRecord.Opening.copy(values: List<StateValue>, counts: List<StateChangeCount>) =
        StateJournalRecord.Opening(processIdentifier, sequence, partStartTimeMs, values, counts)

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
    }
}
