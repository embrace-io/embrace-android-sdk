package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.StateCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    private lateinit var partDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private val counted = mutableListOf<StateCount>()

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        counted.clear()
        partDir = File(sessionsDir, partDirectory.dirName).also(File::mkdirs)
        val target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { partDirectory }
        SessionMetadataWriter(
            target = target,
            metadataSource = { fullyPopulatedMetadata },
            resourceSource = { fullyPopulatedResource },
            envelopeVersion = "0.1.0",
            envelopeType = "spans",
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        CompletedSpansWriter(target, errorHandler).write(listOf(fullyPopulatedSpan))
    }

    @Test
    fun `a part with a journal is read without it when journal reading is disabled`() {
        writeJournal(partDir, journalOpen(), journalChange(1), journalClose(1))

        val part = checkNotNull(service(readStateJournal = false).reconstruct(partDirectory))

        assertNull(part.stateJournal)
        assertNotNull(part.envelope.data.spans)
    }

    @Test
    fun `a part with a journal is read with it when journal reading is enabled`() {
        writeJournal(partDir, journalOpen(), journalChange(1), journalClose(1))

        val part = checkNotNull(service(readStateJournal = true).reconstruct(partDirectory))

        assertEquals(listOf(1L), checkNotNull(part.stateJournal).changes.map { it.seq })
    }

    @Test
    fun `a part with no journal is read with none`() {
        assertNull(checkNotNull(service(readStateJournal = true).reconstruct(partDirectory)).stateJournal)
    }

    @Test
    fun `a journal of an unknown version is skipped and counted without failing the part`() {
        journalFileIn(partDir).writeBytes(
            encodeFramed(StateJournalRecord(header_ = StateJournalHeader(format_version = 99))),
        )

        val part = checkNotNull(service(readStateJournal = true).reconstruct(partDirectory))

        assertNull(part.stateJournal)
        assertEquals(listOf(StateCount.JOURNAL_UNREAD), counted)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a record that does not decode is reported and the records before it are kept`() {
        writeJournal(partDir, journalOpen(), journalChange(1))
        journalFileIn(partDir).appendBytes(byteArrayOf(3, 0x0F, 0x0F, 0x0F))

        val part = checkNotNull(service(readStateJournal = true).reconstruct(partDirectory))

        assertEquals(listOf(1L), checkNotNull(part.stateJournal).changes.map { it.seq })
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    private fun service(readStateJournal: Boolean) = SessionReconstructionService(
        sessionsDir = lazy { sessionsDir },
        errorHandler = errorHandler,
        readStateJournal = readStateJournal,
        stateCounter = { counted.add(it) },
    )
}
