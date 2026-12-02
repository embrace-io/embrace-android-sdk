package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeStateRecorder
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalContents
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.state.journal.StateAppendListener
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.After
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers how the part writer begins and ends each part's state journal, on a real worker thread and real files.
 */
internal class SessionPartWriterStateJournalTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val FIRST_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val SECOND_PART_ID = "cccccccccccccccccccccccccccccccc"
        private const val WAIT_SECONDS = 10L
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: ScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var recorder: FakeStateRecorder
    private lateinit var writeTracker: SessionPartWriteTracker
    private lateinit var appendListener: RecordingListener
    private lateinit var writesComplete: AtomicInteger
    private lateinit var writer: SessionPartWriterImpl
    private lateinit var sessionSpan: FakeEmbraceSdkSpan
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan

    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = "1.0")
        override fun add(key: String, value: String) = Unit
        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = Executors.newSingleThreadScheduledExecutor()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        recorder = FakeStateRecorder()
        writeTracker = SessionPartWriteTracker()
        appendListener = RecordingListener()
        writesComplete = AtomicInteger()
        sessionSpan = FakeEmbraceSdkSpan(type = EmbType.Ux.Session).apply { start(clock.now()) }
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan }
        writer = createWriter(recorder)
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `starting a part opens its journal`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        awaitWorker()

        val switch = recorder.switches.single()
        assertNotNull(switch.next)
        assertEquals(clock.now(), switch.partStartTimeMs)
        assertEquals(0L, journalOf(FIRST_PART_ID).opening.seq)
        assertSame(switch.next, appendListener.appended.single().first)
    }

    @Test
    fun `the next start switches journals in a single recorder call`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = false)
        clock.tick(1000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART_ID)
        awaitWorker()

        assertEquals(2, recorder.switches.size)
        assertTrue(recorder.switches.all { it.next != null })
        assertFalse(journalOf(FIRST_PART_ID).cutShort)
        assertTrue(journalOf(SECOND_PART_ID).cutShort)
    }

    @Test
    fun `a change in the gap between parts lands in the ended part's journal`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = false)
        recorder.change("network", "cell", clock.now())
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART_ID)
        awaitWorker()

        assertEquals(listOf(1L), journalOf(FIRST_PART_ID).changes.map { it.seq })
        assertEquals(1L, journalOf(SECOND_PART_ID).opening.seq)
    }

    @Test
    fun `an ended part stays in progress until its journal is closed`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = false)
        awaitWorker()

        assertTrue(writeTracker.isWriting(directoryOf(FIRST_PART_ID)))
        assertEquals(0, writesComplete.get())

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART_ID)
        awaitWorker()

        assertFalse(writeTracker.isWriting(directoryOf(FIRST_PART_ID)))
        assertEquals(1, writesComplete.get())
    }

    @Test
    fun `the transition hook closes the journal of a part nothing replaced`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = false)
        writer.onSessionPartChangeComplete()
        awaitWorker()

        assertNull(recorder.switches.last().next)
        assertFalse(journalOf(FIRST_PART_ID).cutShort)
        assertFalse(writeTracker.isWriting(directoryOf(FIRST_PART_ID)))
        assertEquals(1, writesComplete.get())

        // the hook does nothing more once the ended part is finished
        writer.onSessionPartChangeComplete()
        assertEquals(2, recorder.switches.size)
    }

    @Test
    fun `a crash closes the journal before the worker drains`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        recorder.change("network", "cell", clock.now())
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = true)
        writer.onSessionPartChangeComplete()
        writer.onCrash()

        assertTrue(executor.isShutdown)
        val journal = journalOf(FIRST_PART_ID)
        assertEquals(listOf(1L), journal.changes.map { it.seq })
        assertFalse(journal.cutShort)
        assertEquals(0, writesComplete.get())
    }

    @Test
    fun `closing the writer closes the open journal`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.close()
        awaitWorker()

        assertNull(recorder.switches.last().next)
        assertFalse(journalOf(FIRST_PART_ID).cutShort)
    }

    @Test
    fun `an orphaned part's journal is closed by the next part's switch`() {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART_ID)
        awaitWorker()

        assertEquals(2, recorder.switches.size)
        assertFalse(journalOf(FIRST_PART_ID).cutShort)
    }

    @Test
    fun `without a recorder parts finish at once and have no journal`() {
        writer = createWriter(recorder = null)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = false)
        awaitWorker()

        assertFalse(writeTracker.isWriting(directoryOf(FIRST_PART_ID)))
        assertEquals(1, writesComplete.get())
        assertSame(StateJournalRead.Absent, readJournal(FIRST_PART_ID))
    }

    private fun createWriter(recorder: FakeStateRecorder?) = SessionPartWriterImpl(
        sessionsDir = lazy { sessionsDir },
        worker = BackgroundWorker(executor),
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
        ),
        uuidSource = TestUuidSource(),
        clock = clock,
        errorHandler = errorHandler,
        resourceSource = resourceSource,
        metadataSource = { EnvelopeMetadata(userId = "user") },
        currentSessionPartSpan = currentSessionPartSpan,
        inFlightSpanSource = { listOf(sessionSpan) },
        telemetryService = FakeInternalTelemetryService(),
        writeTracker = writeTracker,
        onWritesComplete = { writesComplete.incrementAndGet() },
        stateRecorder = recorder,
        stateAppendListener = { appendListener },
    )

    private fun awaitWorker() {
        executor.submit {}.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun directoryOf(sessionPartId: String): SessionPartDirectory =
        checkNotNull(sessionsDir.list()).mapNotNull(SessionPartDirectory::fromDirName).single {
            it.sessionPartId == sessionPartId
        }

    private fun readJournal(sessionPartId: String): StateJournalRead =
        checkNotNull(
            SessionReconstructionService(lazy { sessionsDir }, errorHandler, readStateJournals = true)
                .reconstruct(directoryOf(sessionPartId)),
        ).stateJournal

    private fun journalOf(sessionPartId: String): StateJournalContents =
        (readJournal(sessionPartId) as StateJournalRead.Read).contents

    private class RecordingListener : StateAppendListener {
        val appended = CopyOnWriteArrayList<Pair<StateJournal, StateJournalRecord>>()

        override fun onAppended(journal: StateJournal, record: StateJournalRecord) {
            appended.add(journal to record)
        }

        override fun onStopped(journal: StateJournal) = Unit
    }
}
