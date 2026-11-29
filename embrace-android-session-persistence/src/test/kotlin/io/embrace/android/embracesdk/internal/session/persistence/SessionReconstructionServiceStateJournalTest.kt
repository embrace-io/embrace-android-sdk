package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class SessionReconstructionServiceStateJournalTest {

    private companion object {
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
    private lateinit var target: SessionPartWriteTarget
    private lateinit var service: SessionReconstructionService

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { partDirectory }
        service = SessionReconstructionService(lazy { sessionsDir }, errorHandler)
        File(sessionsDir, partDirectory.dirName).mkdirs()
        SessionMetadataWriter(
            target = target,
            metadataSource = { fullyPopulatedMetadata },
            resourceSource = { fullyPopulatedResource },
            envelopeVersion = "0.1.0",
            envelopeType = "spans",
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        partFile("completed_spans.pb").writeBytes(completedSpansLog(listOf(inFlightSpanProto)))
        partFile("span_snapshots.pb").writeBytes(
            SpanCollection.ADAPTER.encode(SpanCollection(format_version = FORMAT_VERSION)),
        )
    }

    @Test
    fun `a part decodes with no journal when none is asked for even if the file is there`() {
        writeJournal()
        val part = checkNotNull(service.reconstruct(partDirectory, withStateJournal = false))

        assertNull(part.stateJournal)
        assertEquals(listOf(inFlightSpan), part.envelope.data?.spans)
        assertNoSdkErrors()
    }

    @Test
    fun `a part with no journal file reads as absent when the journal is asked for`() {
        val part = checkNotNull(service.reconstruct(partDirectory, withStateJournal = true))

        assertSame(StateJournalRead.Absent, part.stateJournal)
        assertEquals(listOf(inFlightSpan), part.envelope.data?.spans)
        assertNoSdkErrors()
    }

    @Test
    fun `a part with a journal reads it when asked`() {
        writeJournal()
        val part = checkNotNull(service.reconstruct(partDirectory, withStateJournal = true))

        val read = part.stateJournal as StateJournalRead.Read
        assertEquals(listOf(6L), read.contents.changes.map { it.seq })
        assertEquals(listOf(inFlightSpan), part.envelope.data?.spans)
        assertNoSdkErrors()
    }

    @Test
    fun `a journal of an unsupported version is unread and the part's spans still decode`() {
        val header = StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = 99))
        partFile(STATE_JOURNAL_FILE_NAME).writeBytes(journalBytes(listOf(openingRecord()), header))

        val part = checkNotNull(service.reconstruct(partDirectory, withStateJournal = true))

        assertTrue(part.stateJournal is StateJournalRead.Unread)
        assertEquals(listOf(inFlightSpan), part.envelope.data?.spans)
        assertEquals(listOf("StateJournalReadFail"), errorHandler.sdkErrorMessages.map { it.msg })
    }

    private fun writeJournal() {
        partFile(STATE_JOURNAL_FILE_NAME).writeBytes(
            journalBytes(listOf(openingRecord(), changeRecord(6), StateJournalRecord.Stop)),
        )
    }

    private fun partFile(name: String): File = File(File(sessionsDir, partDirectory.dirName), name)

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }
}
