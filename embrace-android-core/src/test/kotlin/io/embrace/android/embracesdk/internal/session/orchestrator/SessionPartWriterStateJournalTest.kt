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
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.state.DecodedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.journal.StateChangeCount
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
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

internal class SessionPartWriterStateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var bus: EventBus
    private lateinit var recorder: StateRecorder
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var network: StateDeclaration
    private lateinit var screen: StateDeclaration

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        bus = EventBus(errorHandler)
        recorder = StateRecorder(clock, FakeInternalTelemetryService()) { PROCESS }
        recorder.listenTo(bus)
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply {
            sessionPartSpan = FakeEmbraceSdkSpan(name = "session", type = EmbType.Ux.Session).apply { start(clock.now()) }
        }
        network = declare("network")
        screen = declare("screen-automatic")
    }

    @Test
    fun `journal contains opening values and in-session changes`() {
        report(network, "wifi")
        val writer = createWriter()
        // the part's own span says when the part started, which can be before the writer hears of it
        val partStart = checkNotNull(currentSessionPartSpan.current()?.getStartTimeMs())
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        clock.tick(10)
        report(screen, "Home")
        report(network, "wan")
        writer.onSessionPartEnded(PART_ONE)
        writer.onSessionPartChangeComplete()

        with(journalOf(PART_ONE)) {
            assertEquals(PROCESS, opening.processIdentifier)
            assertEquals(1L, opening.sequence)
            assertEquals(partStart, opening.partStartTimeMs)
            assertEquals(listOf(StateValue("network", "wifi", false)), opening.values)
            assertEquals(listOf("screen-automatic" to "Home", "network" to "wan"), changes.map { it.name to it.value })
            assertEquals(listOf(2L, 3L), changes.map { it.sequence })
            assertEquals(3L, checkNotNull(close).sequence)
            assertFalse(stopShown)
        }
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `journal io happens only on the persistence worker`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        report(network, "wifi")
        writer.onSessionPartEnded(PART_ONE)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_TWO)

        assertTrue(sessionsDir.walkTopDown().none { it.name == JOURNAL_FILE_NAME })
        assertEquals(listOf(PART_ONE, PART_TWO), partDirs().map { it.sessionPartId })
        assertNotNull(journalOf(PART_ONE).close)
        assertNull(journalOf(PART_TWO).close)
    }

    @Test
    fun `change during a part transition is journaled by the ending part`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        report(network, "wifi")
        writer.onSessionPartEnded(PART_ONE)
        // the successor has not opened yet, so the ending part's journal is still open
        report(network, "wan")
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_TWO)
        report(network, "none")
        writer.onSessionPartChangeComplete()

        with(journalOf(PART_ONE)) {
            assertEquals(listOf("wifi", "wan"), changes.map { it.value })
            assertEquals(2L, checkNotNull(close).sequence)
        }
        with(journalOf(PART_TWO)) {
            assertEquals(2L, opening.sequence)
            assertEquals(listOf(StateValue("network", "wan", false)), opening.values)
            assertTrue(opening.notInSessionCounts.isEmpty())
            assertEquals(listOf("none"), changes.map { it.value })
            assertNull(close)
        }
    }

    @Test
    fun `out-of-session changes become counts in the next journal opening`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        report(network, "wifi")
        writer.onSessionPartEnded(PART_ONE)
        writer.onSessionPartChangeComplete()
        report(network, "wan")
        report(network, "none")
        report(screen, "Home")
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_TWO)

        assertEquals(listOf("wifi"), journalOf(PART_ONE).changes.map { it.value })
        with(journalOf(PART_TWO)) {
            assertEquals(4L, opening.sequence)
            assertEquals(listOf(StateValue("network", "none", false), StateValue("screen-automatic", "Home", false)), opening.values)
            assertEquals(listOf(StateChangeCount("network", 2), StateChangeCount("screen-automatic", 1)), opening.notInSessionCounts)
            assertTrue(changes.isEmpty())
        }
    }

    @Test
    fun `overlapping part start closes the previous journal and reports an sdk error`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        report(network, "wifi")
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_TWO)
        report(network, "wan")

        assertEquals(1L, checkNotNull(journalOf(PART_ONE).close).sequence)
        assertEquals(listOf("wan"), journalOf(PART_TWO).changes.map { it.value })
        assertEquals(listOf(SdkErrorType.SessionPartEndMissed.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `writer close finalizes the journal`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        report(network, "wifi")
        writer.close()
        report(network, "wan")

        with(journalOf(PART_ONE)) {
            assertEquals(listOf("wifi"), changes.map { it.value })
            assertNotNull(close)
        }
    }

    @Test
    fun `recorder that throws as a part starts does not leave the ended part unsealed`() {
        var failing = false
        val telemetry = FakeInternalTelemetryService()
        val throwing = StateRecorder(clock, telemetry) { if (failing) error("no process identifier") else PROCESS }
        throwing.listenTo(bus)
        val power = declare("power")
        val writeTracker = SessionPartWriteTracker()
        val writer = createWriter(stateRecorder = throwing, writeTracker = writeTracker)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        writer.onSessionPartEnded(PART_ONE)
        failing = true
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_TWO)
        report(power, "low")

        val (ended, started) = partDirs()
        assertFalse(writeTracker.isWriting(ended))
        assertNotNull(journalOf(PART_ONE).close)
        // the part that started is written as any other. Its journal never began, so it has none, and that is counted.
        assertTrue(writeTracker.isWriting(started))
        val reconstruction = SessionReconstructionService(lazy { sessionsDir }, errorHandler)
        assertSame(StateJournalRead.NoJournal, reconstruction.readStateJournal(started))
        assertEquals(listOf(StateCount.JOURNAL_STOPPED.telemetryName), telemetry.appliedLimits.map { it.first })
        assertEquals(listOf(SdkErrorType.StateJournalSwitchFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `no recorder means no journal file`() {
        val writer = createWriter(stateRecorder = null)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_ONE)
        report(network, "wifi")
        writer.onSessionPartEnded(PART_ONE)
        writer.onSessionPartChangeComplete()
        executor.drainWrites()

        assertEquals(listOf(PART_ONE), partDirs().map { it.sessionPartId })
        assertTrue(sessionsDir.walkTopDown().none { it.name == JOURNAL_FILE_NAME })
    }

    private fun createWriter(
        stateRecorder: StateRecorder? = recorder,
        writeTracker: SessionPartWriteTracker = SessionPartWriteTracker(),
    ) = SessionPartWriterImpl(
        sessionsDir = lazy { sessionsDir },
        worker = BackgroundWorker(executor),
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = {
                PersistenceConfig(multiFileEnabled = { true })
            }),
        ),
        uuidSource = TestUuidSource(),
        clock = clock,
        errorHandler = errorHandler,
        resourceSource = RESOURCE_SOURCE,
        metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "user") },
        currentSessionPartSpan = currentSessionPartSpan,
        inFlightSpanSource = { emptyList() },
        telemetryService = FakeInternalTelemetryService(),
        stateRecorder = stateRecorder,
        writeTracker = writeTracker,
    )

    private fun declare(name: String): StateDeclaration =
        StateDeclaration(name, StateLimits.DEFAULT_CHANGE_LIMIT, emptyList(), null).also { bus.emit(StateDeclaration.KEY, it) }

    private fun report(declaration: StateDeclaration, value: String) {
        clock.tick(1)
        bus.emit(StateUpdate.KEY, StateUpdate(declaration, value, false, clock.now(), emptyMap(), 0))
    }

    private fun partDirs(): List<SessionPartDirectory> {
        executor.drainWrites()
        return (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .sortedWith(SessionPartDirectory.comparator)
    }

    private fun journalOf(sessionPartId: String): DecodedStateJournal {
        val directory = partDirs().single { it.sessionPartId == sessionPartId }
        val outcome = SessionReconstructionService(lazy { sessionsDir }, errorHandler).readStateJournal(directory)
        return (outcome as StateJournalRead.Read).journal
    }

    private companion object {
        const val PROCESS = "process-1"
        const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val PART_ONE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val PART_TWO = "cccccccccccccccccccccccccccccccc"
        const val JOURNAL_FILE_NAME = "state_journal.pb"

        val RESOURCE_SOURCE = object : EnvelopeResourceSource {
            override fun getEnvelopeResource() = EnvelopeResource(appVersion = "resource")
            override fun add(key: String, value: String) = Unit
            override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
        }
    }
}
