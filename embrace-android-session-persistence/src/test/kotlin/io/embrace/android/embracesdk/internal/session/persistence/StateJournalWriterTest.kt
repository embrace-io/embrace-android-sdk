package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class StateJournalWriterTest {

    private companion object {
        private const val STATE_JOURNAL_FILE = "state_journal.pb"

        private val partDirectory = SessionPartDirectory(
            timestamp = 1726739283136L,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var progress: StateJournalProgress
    private var stoppedCalls = 0

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        progress = StateJournalProgress()
        stoppedCalls = 0
        File(sessionsDir, partDirectory.dirName).mkdirs()
    }

    @Test
    fun `every kind of record round trips`() {
        val records = listOf(
            openingRecord(),
            changeRecord(6, attributes = mapOf("reason" to "user")),
            changeRecord(7, name = "screen", value = "detail", generated = true),
            StateJournalRecord.LimitReached("network", 100, 8, JOURNAL_TIME_MS + 8),
            StateJournalRecord.LimitReached(null, 10_000, 9, JOURNAL_TIME_MS + 9),
            closeRecord(),
        )
        val writer = writer()
        writer.write(records)
        writer.close()

        val read = readJournal() as StateJournalRead.Read
        assertEquals(records.map(::describe).sorted(), describeContents(read).sorted())
        assertFalse(read.contents.stopped)
        assertNull(read.corruption)
        assertNotNull(read.contents.close)
        assertEquals(2, read.contents.limits.size)
        assertNoSdkErrors()
    }

    @Test
    fun `existing bytes in the file are never modified`() {
        val writer = writer()
        var before = ByteArray(0)
        listOf(openingRecord(), changeRecord(6), changeRecord(7), closeRecord()).forEach { record ->
            writer.write(listOf(record))
            val after = journalFile().readBytes()
            assertTrue(after.size > before.size)
            assertTrue(before.contentEquals(after.copyOf(before.size)))
            before = after
        }
    }

    @Test
    fun `a change costs the same bytes however many came before`() {
        val writer = writer()
        writer.write(listOf(openingRecord(seq = 0)))
        val sampled = setOf(1, 10, 1_000, 10_000)
        val sizes = HashMap<Int, Long>()
        var previous = journalFile().length()
        for (n in 1..10_000) {
            writer.write(listOf(changeRecord(seq = n.toLong(), value = "cell")))
            val length = journalFile().length()
            if (n in sampled) {
                sizes[n] = length - previous
            }
            previous = length
        }
        assertEquals(1, sizes.values.toSet().size)
        assertEquals(4, sizes.size)
    }

    @Test
    fun `progress counts each record written but not the stop record`() {
        val writer = writer()
        writer.write(listOf(openingRecord(), changeRecord(6)))
        assertEquals(2, progress.appended)
        writer.write(listOf(changeRecord(7)))
        assertEquals(3, progress.appended)
        assertFalse(progress.stopped)
    }

    @Test
    fun `a record larger than the record limit stops the journal`() {
        val writer = writer(maxRecordBytes = 200)
        writer.write(listOf(openingRecord(), changeRecord(6, value = "x".repeat(500)), changeRecord(7)))

        assertStopped(expectedAppended = 1)
        writer.write(listOf(changeRecord(8)))
        assertStopped(expectedAppended = 1)
        assertJournalEndsWithStop(changes = 0)
    }

    @Test
    fun `a record that would push the file over the size limit stops the journal`() {
        val change = changeRecord(6)
        val fixedBytes = STATE_JOURNAL_VERSION_HEADER.size + openingRecord().toEntryBytes().size +
            STATE_JOURNAL_STOP_ENTRY.size
        val maxBytes = (fixedBytes + 2 * change.toEntryBytes().size).toLong()
        val writer = writer(maxBytes = maxBytes)
        writer.write(listOf(openingRecord(), change, changeRecord(7), changeRecord(8)))

        assertStopped(expectedAppended = 3)
        val sizeAfterStop = journalFile().length()
        assertTrue(sizeAfterStop <= maxBytes)
        writer.write(listOf(StateJournalRecord.Close(8, 0, null, emptyList())))
        assertStopped(expectedAppended = 3)
        assertEquals(sizeAfterStop, journalFile().length())
        assertJournalEndsWithStop(changes = 2)
    }

    @Test
    fun `a part folder deleted before a write stops the journal with no file`() {
        File(sessionsDir, partDirectory.dirName).deleteRecursively()
        val writer = writer()
        writer.write(listOf(openingRecord()))

        assertTrue(progress.stopped)
        assertEquals(0, progress.appended)
        assertEquals(1, stoppedCalls)
        assertTrue(errorHandler.sdkErrorMessages.isNotEmpty())
        assertFalse(journalFile().exists())
    }

    @Test
    fun `an opening too large to write means the journal never starts`() {
        val writer = writer(maxRecordBytes = 50)
        writer.write(listOf(openingRecord(), changeRecord(6)))

        assertStopped(expectedAppended = 0)
        assertTrue(readJournal() is StateJournalRead.Unread)
    }

    private fun writer(
        maxBytes: Long = MAX_PART_FILE_BYTES,
        maxRecordBytes: Long = MAX_RECORD_BYTES,
    ): StateJournalWriter = StateJournalWriter(
        target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { partDirectory },
        errorHandler = errorHandler,
        progress = progress,
        maxBytes = maxBytes,
        maxRecordBytes = maxRecordBytes,
        onStopped = { stoppedCalls++ },
    )

    private fun journalFile(): File = File(File(sessionsDir, partDirectory.dirName), STATE_JOURNAL_FILE)

    private fun readJournal(): StateJournalRead = journalFile().source().buffer().use(::readStateJournal)

    private fun describeContents(read: StateJournalRead.Read): List<String> = with(read.contents) {
        listOf(describe(opening)) + changes.map(::describe) + limits.map(::describe) + listOfNotNull(close?.let(::describe))
    }

    private fun assertStopped(expectedAppended: Int) {
        assertTrue(progress.stopped)
        assertEquals(expectedAppended, progress.appended)
        assertEquals(1, stoppedCalls)
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals("StateJournalWriteFail", errorHandler.sdkErrorMessages.single().msg)
    }

    private fun assertJournalEndsWithStop(changes: Int) {
        val read = readJournal() as StateJournalRead.Read
        assertTrue(read.contents.stopped)
        assertNull(read.contents.close)
        assertNull(read.corruption)
        assertEquals(changes, read.contents.changes.size)
    }

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }
}
