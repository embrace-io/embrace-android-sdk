package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal class SessionReconstructionServiceStateJournalTest {

    private companion object {
        private const val TIMESTAMP = 1726739283136L
        private const val WAIT_SECONDS = 10L

        private val partDirectory = SessionPartDirectory(
            timestamp = TIMESTAMP,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var executor: ScheduledExecutorService
    private lateinit var target: SessionPartWriteTarget

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        executor = Executors.newSingleThreadScheduledExecutor()
        target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { partDirectory }
        File(sessionsDir, partDirectory.dirName).mkdirs()
        val metadataWriter = SessionMetadataWriter(
            target = target,
            metadataSource = { fullyPopulatedMetadata },
            resourceSource = { fullyPopulatedResource },
            envelopeVersion = "0.1.0",
            envelopeType = "spans",
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        )
        assertTrue(metadataWriter.write())
        assertTrue(CompletedSpansWriter(target, errorHandler).write(listOf(fullyPopulatedSpan)))
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `a journal the writer left is read with the part`() {
        writeJournal(
            StateJournalRecord.Opening("test-process", 0, TIMESTAMP, listOf(StateEntry("network", "wifi", false)), emptyMap()),
            StateJournalRecord.Change(1, TIMESTAMP + 1, "network", "cell", false, emptyMap()),
        )

        val journal = checkNotNull(service(readStateJournals = true).reconstruct(partDirectory)).stateJournal

        val contents = (journal as StateJournalRead.Read).contents
        assertEquals(listOf("cell"), contents.changes.map { it.value })
        assertTrue(contents.cutShort)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a journal is not read where journals are not read`() {
        writeJournal(StateJournalRecord.Opening("test-process", 0, TIMESTAMP, emptyList(), emptyMap()))
        assertSame(StateJournalRead.Absent, checkNotNull(service(readStateJournals = false).reconstruct(partDirectory)).stateJournal)
    }

    @Test
    fun `a part with no journal reads as having none`() {
        assertSame(StateJournalRead.Absent, checkNotNull(service(readStateJournals = true).reconstruct(partDirectory)).stateJournal)
    }

    @Test
    fun `an undecodable journal is unread and tracked while the part still decodes`() {
        journalFile().writeBytes(byteArrayOf(0x08, 0x01, 0x12, 0x03, 0x0A, 0x05, 0x01))

        val part = checkNotNull(service(readStateJournals = true).reconstruct(partDirectory))

        assertSame(StateJournalRead.Unread, part.stateJournal)
        assertEquals(listOf(SdkErrorType.StateJournalReadFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
        // the rest of the part is still delivered
        assertEquals(listOf(fullyPopulatedSpan), part.envelope.data.spans)
    }

    @Test
    fun `a journal whose read throws something other than an I-O error is unread and not tracked`() {
        val source = JournalThrowingSource(FileSessionPartSource(File(sessionsDir, partDirectory.dirName)))

        val part = checkNotNull(SessionPartDecoder(errorHandler, readStateJournal = true).decode(source))

        assertSame(StateJournalRead.Unread, part.stateJournal)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
        assertEquals(listOf(fullyPopulatedSpan), part.envelope.data.spans)
    }

    private fun service(readStateJournals: Boolean) =
        SessionReconstructionService(lazy { sessionsDir }, errorHandler, readStateJournals)

    private fun writeJournal(vararg records: StateJournalRecord) {
        val writer =
            StateJournalWriter(target, BackgroundWorker(executor), errorHandler, FakeInternalTelemetryService())
        records.forEach { writer.handOver(it) }
        executor.submit { writer.close() }.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun journalFile(): File = File(File(sessionsDir, partDirectory.dirName), STATE_JOURNAL_FILE_NAME)

    /**
     * Serves a part's files from [files], and a journal whose first read throws an unchecked exception.
     */
    private class JournalThrowingSource(private val files: SessionPartSource) : SessionPartSource {
        override fun exists(file: SessionPartFile): Boolean {
            return file == SessionPartFile.STATE_JOURNAL || files.exists(file)
        }

        override fun open(file: SessionPartFile): BufferedSource? = if (file == SessionPartFile.STATE_JOURNAL) {
            object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long = error("unreadable")
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }.buffer()
        } else {
            files.open(file)
        }

        override fun sizeBytes(file: SessionPartFile): Long = files.sizeBytes(file)
    }
}
