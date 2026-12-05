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
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.session.persistence.journal.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.declaration.StateDeclaration
import io.embrace.android.embracesdk.internal.state.declaration.StateUpdate
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Journal lifecycle as driven by [SessionPartWriterImpl] across session part transitions.
 */
internal class SessionPartWriterJournalTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val FIRST_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val SECOND_PART_ID = "cccccccccccccccccccccccccccccccc"
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var recorder: StateRecorder
    private lateinit var writer: SessionPartWriterImpl
    private val network = StateDeclaration("network", 100, emptyList(), null)
    private var writesCompleted = 0
    private var processIdentifierThrows = false

    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = "1.0")
        override fun add(key: String, value: String) = Unit
        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetry = FakeInternalTelemetryService()
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock)
        val processIdentifier = { "process-a".also { check(!processIdentifierThrows) { "no process identifier" } } }
        recorder = StateRecorder(clock, telemetry, processIdentifier, null).apply { declare(network) }
        writesCompleted = 0
        writer = SessionPartWriterImpl(
            sessionsDir = lazy { sessionsDir },
            worker = BackgroundWorker(executor),
            configService = FakeConfigService(
                config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            ),
            uuidSource = TestUuidSource(),
            clock = clock,
            errorHandler = errorHandler,
            resourceSource = resourceSource,
            metadataSource = { EnvelopeMetadata() },
            currentSessionPartSpan = currentSessionPartSpan,
            inFlightSpanSource = ::activeSpans,
            telemetryService = telemetry,
            onWritesComplete = { writesCompleted++ },
            stateRecorder = recorder,
        )
    }

    @Test
    fun `a change made while one part ends and the next starts is listed in the part that ended`() {
        report("unknown")
        startPart(FIRST_PART_ID)
        report("wifi")
        writer.onSessionPartEnded(FIRST_PART_ID)
        report("none")
        startPart(SECOND_PART_ID)
        writer.onPartChangeComplete()
        executor.drainWrites()

        val first = journalOf(FIRST_PART_ID)
        assertEquals(listOf(2L, 3L), first.changes.map { it.seq })
        assertEquals(3L, first.close?.lastSeq)
        val second = journalOf(SECOND_PART_ID)
        assertEquals(3L, second.opening.seq)
        assertTrue(second.opening.notInSessionCounts.isEmpty())
        assertEquals(StateValue("none", false), second.opening.values.single().value)
    }

    @Test
    fun `delivery waits until the journal close is queued`() {
        startPart(FIRST_PART_ID)
        report("wifi")
        writer.onSessionPartEnded(FIRST_PART_ID)
        executor.drainWrites()
        assertEquals(0, writesCompleted)
        startPart(SECOND_PART_ID)
        executor.drainWrites()
        assertEquals(1, writesCompleted)
        assertNotNull(journalOf(FIRST_PART_ID).close)
    }

    @Test
    fun `final part's journal is closed once the part change completes`() {
        startPart(FIRST_PART_ID)
        report("wifi")
        writer.onSessionPartEnded(FIRST_PART_ID)
        writer.onPartChangeComplete()
        report("none")
        executor.drainWrites()
        assertEquals(1, writesCompleted)
        assertEquals(1L, journalOf(FIRST_PART_ID).close?.lastSeq)

        startPart(SECOND_PART_ID)
        executor.drainWrites()
        assertEquals(listOf("network" to 1), journalOf(SECOND_PART_ID).opening.notInSessionCounts.map { it.name to it.count })
    }

    @Test
    fun `JVM crash queues the journal close before waiting on the worker`() {
        startPart(FIRST_PART_ID)
        report("wifi")
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = true)
        writer.onPartChangeComplete()
        executor.blockingMode = false
        writer.onCrash()
        assertEquals(1L, journalOf(FIRST_PART_ID).close?.lastSeq)
    }

    @Test
    fun `stopping the SDK closes the journal`() {
        startPart(FIRST_PART_ID)
        report("wifi")
        writer.close()
        executor.drainWrites()
        assertEquals(1L, journalOf(FIRST_PART_ID).close?.lastSeq)
    }

    @Test
    fun `recorder failure during a part change is reported and the change completes`() {
        startPart(FIRST_PART_ID)
        report("wifi")
        writer.onSessionPartEnded(FIRST_PART_ID)
        processIdentifierThrows = true
        startPart(SECOND_PART_ID)
        writer.onPartChangeComplete()
        executor.drainWrites()

        assertTracked(SdkErrorType.StateJournalLifecycleFail)
        // ended part is delivered without a close record; the new part's journal is never opened
        assertNull(journalOf(FIRST_PART_ID).close)
        assertEquals(1, writesCompleted)
        assertEquals(JournalReadOutcome.Absent, readJournal(SECOND_PART_ID))
        assertEquals(listOf("state_journal_stopped", "state_journal_stopped"), telemetry.appliedLimits.map { it.first })
    }

    @Test
    fun `the part's span start is what its journal opens with`() {
        startPart(FIRST_PART_ID, spanStartMs = 12_345)
        executor.drainWrites()
        assertEquals(12_345L, journalOf(FIRST_PART_ID).opening.partStartMs)
    }

    private fun report(text: String) = recorder.update(StateUpdate(network, StateValue(text, false), clock.now(), emptyMap(), 0))

    private fun activeSpans(): List<EmbraceSdkSpan> =
        listOfNotNull(currentSessionPartSpan.current()?.takeIf { it.isRecording })

    private fun startPart(sessionPartId: String, spanStartMs: Long = clock.now()) {
        currentSessionPartSpan.sessionPartSpan = FakeEmbraceSdkSpan(type = EmbType.Ux.Session).apply { start(spanStartMs) }
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, sessionPartId)
    }

    private fun journalOf(sessionPartId: String): ReadJournal = (readJournal(sessionPartId) as JournalReadOutcome.Readable).journal

    private fun readJournal(sessionPartId: String): JournalReadOutcome {
        val dir = (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == sessionPartId }
        return StateJournalReader(errorHandler).read(File(File(sessionsDir, dir.dirName), STATE_JOURNAL_FILE_NAME))
    }

    private fun assertTracked(type: SdkErrorType) {
        assertTrue(errorHandler.sdkErrorMessages.any { it.msg == type.toString() })
    }
}
