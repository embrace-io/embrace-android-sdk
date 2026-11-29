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
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadout
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalResult
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.JournalTicket
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateReplay
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.After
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Tests how a session part's state journal is opened, switched, closed and sealed as parts start and end, using the real recorder.
 */
internal class SessionPartWriterStateJournalTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val FIRST_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val SECOND_PART_ID = "cccccccccccccccccccccccccccccccc"
        private const val STATE = "foreground"
        private const val WAIT_SECONDS = 10L
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var stateRecorder: StateRecorder
    private lateinit var declaration: StateDeclaration
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var writer: SessionPartWriterImpl
    private val tickets = mutableListOf<JournalTicket>()
    private var realExecutor: ScheduledExecutorService? = null

    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = "1")

        override fun add(key: String, value: String) = Unit

        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    private val capturingReplay = object : StateReplay {
        override fun onPartOpen(ticket: JournalTicket, startMs: Long, snapshot: StateSnapshot) {
            tickets.add(ticket)
        }

        override fun onChange(
            ticket: JournalTicket,
            change: JournalRecord.Change,
            previous: StateValue?,
            snapshot: StateSnapshot,
        ): Boolean {
            tickets.add(ticket)
            return true
        }
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        tickets.clear()
        stateRecorder = StateRecorder(clock, replay = capturingReplay)
        declaration = StateDeclaration.create(STATE, limit = 100)
        stateRecorder.onDeclaration(declaration)
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply {
            sessionPartSpan = FakeEmbraceSdkSpan(type = EmbType.Ux.Session).apply { start(clock.now()) }
        }
        writer = createWriter(BackgroundWorker(executor))
    }

    @After
    fun tearDown() {
        realExecutor?.shutdownNow()
    }

    @Test
    fun `a change made between a part's end and the next part's start is recorded in the first part`() {
        startPart(FIRST_PART_ID)
        report("a")
        writer.onSessionPartEnded(FIRST_PART_ID)
        report("b")
        startPart(SECOND_PART_ID)
        writer.onBoundaryComplete()
        report("c")
        writer.onSessionPartEnded(SECOND_PART_ID)
        writer.onBoundaryComplete()
        drain()

        val first = readout(FIRST_PART_ID)
        assertEquals(listOf("a", "b"), first.changes.map { it.value.text })
        assertEquals(listOf(1L, 2L), first.changes.map { it.seq })
        assertEquals(2L, checkNotNull(first.close).lastSeq)
        assertFalse(first.truncated)

        // the next part starts with the value the first one ended with, so no change is lost between them
        val second = readout(SECOND_PART_ID)
        assertEquals(2L, checkNotNull(second.open).seq)
        assertEquals(StateValue.of("b"), second.open?.values?.single()?.second)
        assertEquals(listOf("c"), second.changes.map { it.value.text })
        assertEquals(3L, second.changes.single().seq)
        assertEquals(emptyMap<String, Int>(), second.open?.notInSessionCounts)
        assertFalse(second.truncated)
    }

    @Test
    fun `each part's journal holds a header, the opening record, its changes and the close record in that order`() {
        startPart(FIRST_PART_ID)
        report("a")
        report("b")
        writer.onSessionPartEnded(FIRST_PART_ID)
        startPart(SECOND_PART_ID)
        report("c")
        writer.onSessionPartEnded(SECOND_PART_ID)
        writer.onBoundaryComplete()
        drain()

        assertEquals(listOf("header", "open", "change", "change", "close"), kindsIn(FIRST_PART_ID))
        assertEquals(listOf("header", "open", "change", "close"), kindsIn(SECOND_PART_ID))
    }

    @Test
    fun `with no part following, the journal closes when the boundary completes and not before`() {
        startPart(FIRST_PART_ID)
        report("a")
        writer.onSessionPartEnded(FIRST_PART_ID)
        drain()

        // the boundary has not completed, so the journal is still open
        assertNull(readout(FIRST_PART_ID).close)

        writer.onBoundaryComplete()
        drain()

        with(readout(FIRST_PART_ID)) {
            assertEquals(1L, checkNotNull(close).lastSeq)
            assertFalse(truncated)
        }
    }

    @Test
    fun `with no part following, later changes are only counted in the next journal's not-in-session counts`() {
        startPart(FIRST_PART_ID)
        report("a")
        writer.onSessionPartEnded(FIRST_PART_ID)
        writer.onBoundaryComplete()
        report("b")
        report("c")
        startPart(SECOND_PART_ID)
        writer.onSessionPartEnded(SECOND_PART_ID)
        writer.onBoundaryComplete()
        drain()

        assertEquals(listOf("a"), readout(FIRST_PART_ID).changes.map { it.value.text })
        with(checkNotNull(readout(SECOND_PART_ID).open)) {
            assertEquals(3L, seq)
            assertEquals(mapOf(STATE to 2), notInSessionCounts)
            assertEquals(StateValue.of("c"), values.single().second)
        }
    }

    @Test
    fun `a part that ends in a crash closes its journal at once and a later change is not recorded in it`() {
        startPart(FIRST_PART_ID)
        report("a")
        writer.onSessionPartEnded(FIRST_PART_ID, crashing = true)
        report("b")
        drain()

        with(readout(FIRST_PART_ID)) {
            assertEquals(listOf("a"), changes.map { it.value.text })
            assertEquals(1L, checkNotNull(close).lastSeq)
        }
    }

    @Test
    fun `a part started before the previous one ended closes the previous journal and opens a new one`() {
        startPart(FIRST_PART_ID)
        report("a")
        startPart(SECOND_PART_ID)
        report("b")
        writer.onSessionPartEnded(SECOND_PART_ID)
        writer.onBoundaryComplete()
        drain()

        assertEquals(listOf("a"), readout(FIRST_PART_ID).changes.map { it.value.text })
        assertNotNull(readout(FIRST_PART_ID).close)
        assertEquals(listOf("b"), readout(SECOND_PART_ID).changes.map { it.value.text })
    }

    @Test
    fun `while the worker is held, a change is in the snapshot with its record pending, and the caller does not wait`() {
        startPart(FIRST_PART_ID)
        val opening = tickets.size

        val done = CountDownLatch(1)
        Thread {
            report("a")
            done.countDown()
        }.start()

        assertTrue("reporting a change waited for the worker", done.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(StateValue.of("a"), stateRecorder.current().valueOf(STATE))
        assertEquals(opening + 1, tickets.size)
        assertEquals(JournalTicket.PENDING, tickets.last().outcome)
        assertTrue(sessionsDir.walkTopDown().none { it.name == "state_journal.pb" })

        executor.runCurrentlyBlocked()

        assertEquals(JournalTicket.APPENDED, tickets.last().outcome)
        assertEquals(listOf("a"), readout(FIRST_PART_ID).changes.map { it.value.text })
    }

    @Test
    fun `a burst of changes is appended in order once the worker runs`() {
        startPart(FIRST_PART_ID)
        repeat(50) { report("v$it") }
        assertTrue(tickets.all { it.outcome == JournalTicket.PENDING })
        executor.runCurrentlyBlocked()

        assertTrue(tickets.all { it.outcome == JournalTicket.APPENDED })
        assertEquals((1L..50L).toList(), readout(FIRST_PART_ID).changes.map { it.seq })
    }

    @Test
    fun `a process crash appends the journal's close record before the wait ends`() {
        val pool = Executors.newSingleThreadScheduledExecutor().also { realExecutor = it }
        val crashWriter = createWriter(BackgroundWorker(pool))
        crashWriter.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        report("a")
        report("b")

        crashWriter.onSessionPartEnded(FIRST_PART_ID, crashing = true)
        crashWriter.onCrash()

        with(readout(FIRST_PART_ID)) {
            assertEquals(listOf("a", "b"), changes.map { it.value.text })
            assertEquals(2L, checkNotNull(close).lastSeq)
            assertFalse(truncated)
        }
    }

    @Test
    fun `a crash after a part ended, before the next one started, closes its journal too`() {
        val pool = Executors.newSingleThreadScheduledExecutor().also { realExecutor = it }
        val crashWriter = createWriter(BackgroundWorker(pool))
        crashWriter.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART_ID)
        report("a")
        crashWriter.onSessionPartEnded(FIRST_PART_ID)

        crashWriter.onCrash()

        with(readout(FIRST_PART_ID)) {
            assertEquals(listOf("a"), changes.map { it.value.text })
            assertNotNull(close)
        }
    }

    @Test
    fun `sealing a part after a drain releases its journal and keeps what was appended`() {
        startPart(FIRST_PART_ID)
        report("a")
        writer.onSessionPartEnded(FIRST_PART_ID)
        writer.onBoundaryComplete()
        drain()

        assertTrue(tickets.all { it.outcome == JournalTicket.APPENDED })
        assertEquals(listOf("header", "open", "change", "close"), kindsIn(FIRST_PART_ID))
        // the file can be deleted once sealed, as when a delivered part's directory is removed
        assertTrue(journalFile(FIRST_PART_ID).delete())
    }

    private fun createWriter(worker: BackgroundWorker) = SessionPartWriterImpl(
        lazy { sessionsDir },
        worker,
        FakeConfigService(config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) })),
        TestUuidSource(),
        clock,
        FakeErrorHandler(throwOnSdkError = false),
        resourceSource,
        { EnvelopeMetadata(userId = "user") },
        currentSessionPartSpan,
        { emptyList() },
        FakeInternalTelemetryService(),
        stateRecorder = stateRecorder,
    )

    private fun startPart(sessionPartId: String) {
        clock.tick(10)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, sessionPartId)
    }

    private fun report(value: String) {
        clock.tick(10)
        stateRecorder.onUpdate(StateUpdate(declaration, StateValue.of(value), clock.now()))
    }

    private fun drain() = executor.drainWrites()

    private fun dirFor(sessionPartId: String): SessionPartDirectory =
        (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == sessionPartId }

    private fun journalFile(sessionPartId: String): File =
        File(File(sessionsDir, dirFor(sessionPartId).dirName), "state_journal.pb")

    private fun readout(sessionPartId: String): StateJournalReadout {
        val result = StateJournalReader.read(File(sessionsDir, dirFor(sessionPartId).dirName))
        return (result as StateJournalResult.Read).readout
    }

    /**
     * The kind of each record in the part's journal file, in append order.
     */
    private fun kindsIn(sessionPartId: String): List<String> {
        val bytes = journalFile(sessionPartId).readBytes()
        val kinds = mutableListOf<String>()
        var offset = 0
        while (offset < bytes.size) {
            var length = 0
            var shift = 0
            while (true) {
                val b = bytes[offset++].toInt()
                length = length or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            val record = StateJournalRecord.ADAPTER.decode(bytes.copyOfRange(offset, offset + length))
            offset += length
            kinds.add(
                when {
                    record.header_ != null -> "header"
                    record.open_ != null -> "open"
                    record.change != null -> "change"
                    record.limit != null -> "limit"
                    record.close != null -> "close"
                    record.stop != null -> "stop"
                    else -> "unknown"
                },
            )
        }
        return kinds
    }
}
