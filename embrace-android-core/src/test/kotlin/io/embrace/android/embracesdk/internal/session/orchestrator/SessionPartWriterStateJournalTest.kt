package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRead
import io.embrace.android.embracesdk.internal.state.MAX_STATE_VALUE_LENGTH
import io.embrace.android.embracesdk.internal.state.StateJournalContents
import io.embrace.android.embracesdk.internal.state.StateRig
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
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

internal class SessionPartWriterStateJournalTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val FIRST_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val SECOND_PART_ID = "cccccccccccccccccccccccccccccccc"
        private const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"
        private const val STATES_TOO_MANY_TO_OPEN = 600
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var rig: StateRig
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private var journalProgressCalls = 0
    private val writerTelemetry = FakeInternalTelemetryService()

    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = "resource")

        override fun add(key: String, value: String) = Unit

        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        rig = StateRig(clock = clock)
        journalProgressCalls = 0
        val sessionSpan = FakeEmbraceSdkSpan(name = "span0", type = EmbType.Ux.Session).apply { start(clock.now()) }
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan }
    }

    private fun createWriter(withRecorder: Boolean = true) = SessionPartWriterImpl(
        sessionsDir = lazy { sessionsDir },
        worker = BackgroundWorker(executor),
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
        ),
        uuidSource = TestUuidSource(),
        clock = clock,
        errorHandler = errorHandler,
        resourceSource = resourceSource,
        metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "user") },
        currentSessionPartSpan = currentSessionPartSpan,
        inFlightSpanSource = { emptyList() },
        telemetryService = writerTelemetry,
        stateRecorder = if (withRecorder) rig.recorder else null,
        onStateJournalProgress = { journalProgressCalls++ },
    )

    private fun SessionPartWriter.start(sessionPartId: String) {
        clock.tick(1000)
        onSessionPartStarted(clock.now(), USER_SESSION_ID, sessionPartId)
    }

    private fun drain() = executor.drainWrites()

    private fun partDirectory(sessionPartId: String): SessionPartDirectory =
        checkNotNull(sessionsDir.list())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == sessionPartId }

    private fun journalFile(sessionPartId: String): File =
        File(File(sessionsDir, partDirectory(sessionPartId).dirName), STATE_JOURNAL_FILE_NAME)

    private fun readJournal(sessionPartId: String): StateJournalRead? {
        drain()
        val reconstruction = SessionReconstructionService(lazy { sessionsDir }, errorHandler)
        return reconstruction.reconstruct(partDirectory(sessionPartId), withStateJournal = true)?.stateJournal
    }

    private fun contentsOf(sessionPartId: String): StateJournalContents {
        val read = readJournal(sessionPartId) as StateJournalRead.Read
        assertNull(read.corruption)
        return read.contents
    }

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `starting a part creates a journal that begins with the full state snapshot and then lists each change`() {
        val state = rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        drain()

        assertTrue(journalFile(FIRST_PART_ID).isFile)
        val opened = contentsOf(FIRST_PART_ID)
        assertEquals("initial", opened.opening.snapshot.valueOf("a")?.text)
        assertEquals(1L, opened.opening.snapshot.seq)
        assertEquals(partDirectory(FIRST_PART_ID).timestamp, opened.opening.partStartTimeMs)
        assertEquals(emptyList<Any>(), opened.changes)
        assertNull(opened.close)

        state.onStateChange("x", clock.now())
        val changed = contentsOf(FIRST_PART_ID)
        assertEquals(listOf("x"), changed.changes.map { it.value.text })
        assertTrue(journalProgressCalls > 0)
        assertNoSdkErrors()
    }

    @Test
    fun `a journal that can no longer be written is counted once and the values stay right`() {
        // enough long values that the journal's first record is larger than a single record may be
        repeat(STATES_TOO_MANY_TO_OPEN) { rig.start("s$it", defaultValue = "x".repeat(MAX_STATE_VALUE_LENGTH)) }
        val state = rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        drain()

        state.onStateChange("x", clock.now())
        drain()
        state.onStateChange("y", clock.now())
        drain()

        val stops = writerTelemetry.appliedLimits.count { it.first == SessionPartWriterImpl.STATE_JOURNAL_STOPPED_LIMIT_TYPE }
        assertEquals(1, stops)
        assertEquals("y", rig.recorder.snapshots.current().valueOf("a")?.text)
        assertEquals(STATES_TOO_MANY_TO_OPEN + 3L, rig.recorder.snapshots.current().seq)
    }

    @Test
    fun `a change reported between the end of a part and the start of the next is listed in the first part`() {
        val state = rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID)
        state.onStateChange("between", clock.now())
        writer.start(SECOND_PART_ID)

        val first = contentsOf(FIRST_PART_ID)
        assertEquals(listOf("between"), first.changes.map { it.value.text })
        assertNotNull(first.close)
        assertEquals(2L, checkNotNull(first.close).lastSeq)

        val second = contentsOf(SECOND_PART_ID)
        assertEquals("between", second.opening.snapshot.valueOf("a")?.text)
        assertEquals(2L, second.opening.snapshot.seq)
        assertEquals(emptyMap<String, Int>(), second.opening.notInSessionCounts)
        assertNull(second.close)
        assertNoSdkErrors()
    }

    @Test
    fun `a part that ended with no new part is closed once the transition settles`() {
        val state = rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID)

        // a next part may still start, so the journal is left open
        assertNull(contentsOf(FIRST_PART_ID).close)

        writer.onSessionPartTransitionSettled()
        assertNotNull(contentsOf(FIRST_PART_ID).close)

        // a change reported after that belongs to no part and is counted in the next part's opening
        state.onStateChange("late", clock.now())
        assertEquals(emptyList<Any>(), contentsOf(FIRST_PART_ID).changes)
        writer.start(SECOND_PART_ID)
        val second = contentsOf(SECOND_PART_ID)
        assertEquals(mapOf("a" to 1), second.opening.notInSessionCounts)
        assertEquals("late", second.opening.snapshot.valueOf("a")?.text)
        assertNoSdkErrors()
    }

    @Test
    fun `a crashing part end writes the close without waiting for the transition to settle`() {
        rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = true)

        assertNotNull(contentsOf(FIRST_PART_ID).close)
        assertNoSdkErrors()
    }

    @Test
    fun `stopping the SDK writes the close of the part in progress`() {
        rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        assertNull(contentsOf(FIRST_PART_ID).close)

        writer.close()

        assertNotNull(contentsOf(FIRST_PART_ID).close)
        assertNoSdkErrors()
    }

    @Test
    fun `stopping the SDK writes the close of a part that ended and is waiting for the next`() {
        rig.start("a")
        val writer = createWriter()
        writer.start(FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID)
        assertNull(contentsOf(FIRST_PART_ID).close)

        writer.close()

        assertNotNull(contentsOf(FIRST_PART_ID).close)
        assertNoSdkErrors()
    }

    @Test
    fun `with no recorder no journal is made and settling the transition does nothing`() {
        val writer = createWriter(withRecorder = false)
        writer.start(FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID)
        writer.onSessionPartTransitionSettled()
        drain()

        assertFalse(journalFile(FIRST_PART_ID).exists())
        assertEquals(0, journalProgressCalls)
        assertNoSdkErrors()
    }
}
