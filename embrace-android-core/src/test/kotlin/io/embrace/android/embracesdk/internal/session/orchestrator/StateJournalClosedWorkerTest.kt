package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorderImpl
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.Worker
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The SDK's worker pool cancels a task it can no longer run rather than throwing, so these check that the journal still
 * notices and stops, through the recorder the SDK reports into.
 */
internal class StateJournalClosedWorkerTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var pool: WorkerThreadPoolImpl
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var replay: SettlingReplaySink
    private lateinit var clock: FakeClock
    private lateinit var recorder: StateRecorderImpl
    private lateinit var network: StateDeclaration

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        assertTrue(File(sessionsDir, PART.dirName).mkdirs())
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        pool = WorkerThreadPoolImpl(errorHandler)
        telemetryService = FakeInternalTelemetryService()
        replay = SettlingReplaySink()
        clock = FakeClock(START_MS)
        recorder = StateRecorderImpl(clock, telemetryService, replay, { "test-process" })
        network = StateDeclaration("network", 100, emptyList())
        recorder.onDeclaration(network)
    }

    @After
    fun tearDown() {
        pool.close()
    }

    @Test
    fun `a journal opened on a closed pool stops at its opening while reports carry on`() {
        pool.close()
        recorder.switchJournal(newWriter(), START_MS)
        report("wifi")
        report("cell")

        assertEquals(2L, recorder.currentSnapshot().seq)
        assertStoppedOnce()
        assertEquals(emptyList<StateJournalRecord>(), replay.written)
        // the opening's event is let go, and the changes after the stop never queue one
        assertEquals(listOf(0L), replay.dropped.map(::seqOf))
        assertFalse(journalFile().exists())
    }

    @Test
    fun `a pool that closes during a part keeps what was written and stops the journal once`() {
        recorder.switchJournal(newWriter(), START_MS)
        report("wifi")
        pool.close()
        assertTrue(pool.awaitTermination(WAIT_MS))
        val writtenBytes = journalFile().length()

        report("cell")
        report("none")

        assertEquals(3L, recorder.currentSnapshot().seq)
        assertStoppedOnce()
        assertEquals(listOf(0L, 1L), replay.written.map(::seqOf))
        assertEquals(listOf(2L), replay.dropped.map(::seqOf))
        assertEquals(writtenBytes, journalFile().length())
        assertTrue(writtenBytes > 0)
    }

    private fun newWriter() = StateJournalWriter(
        SessionPartWriteTarget(lazy { sessionsDir }, clock) { PART },
        pool.backgroundWorker(Worker.Background.SessionPersistenceWorker),
        errorHandler,
        telemetryService,
    )

    private fun report(value: String) {
        recorder.onUpdate(StateUpdate(network, value, false, clock.tick(1), emptyMap(), 0))
    }

    private fun assertStoppedOnce() {
        assertEquals(listOf(StateDropCount.JOURNAL_STOPPED.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
        assertEquals(emptyList<Any>(), errorHandler.sdkErrorMessages)
    }

    private fun seqOf(record: StateJournalRecord): Long = when (record) {
        is StateJournalRecord.Opening -> record.seq
        is StateJournalRecord.Change -> record.seq
        is StateJournalRecord.Limit -> record.seq
        is StateJournalRecord.Close -> record.lastSeq
    }

    private fun journalFile() = File(File(sessionsDir, PART.dirName), JOURNAL_FILE_NAME)

    /**
     * Queues nothing to emit, and keeps what the journal settled each opening and change as.
     */
    private class SettlingReplaySink : StateReplaySink {
        val written = CopyOnWriteArrayList<StateJournalRecord>()
        val dropped = CopyOnWriteArrayList<StateJournalRecord>()

        override fun queueSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot): StateJournalEntry = Entry(opening)

        override fun queueChange(change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?): StateJournalEntry =
            Entry(change)

        private inner class Entry(override val record: StateJournalRecord) : StateJournalEntry {
            override fun settle(written: Boolean) {
                (if (written) this@SettlingReplaySink.written else dropped).add(record)
            }
        }
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        const val WAIT_MS = 10_000L
        const val JOURNAL_FILE_NAME = "state_journal.pb"

        val PART = SessionPartDirectory(
            timestamp = START_MS,
            uuid = "d3721de2-490a-433b-cc0f-36423d8b6a0b",
            userSessionId = "cccccccccccccccccccccccccccccccc",
            sessionPartId = "dddddddddddddddddddddddddddddddd",
        )
    }
}
