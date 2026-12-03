package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.state.DecodedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ScheduledExecutorService

internal class PartStateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var settled: MutableList<Pair<Long, Boolean>>

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        File(sessionsDir, PART.dirName).mkdirs()
        executor = BlockingScheduledExecutorService(FakeClock(), true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        settled = mutableListOf()
    }

    @Test
    fun `worker appends records in hand-over order and settles each`() {
        val journal = createJournal()
        assertTrue(journal.handOver(OPENING, null))
        (1L..3L).forEach { assertTrue(journal.handOver(change(it), settlement(it))) }

        // nothing is written, and nothing settled, on the thread that hands a record over
        assertFalse(journalFile().exists())
        assertTrue(settled.isEmpty())

        executor.runCurrentlyBlocked()
        assertEquals(listOf(1L to true, 2L to true, 3L to true), settled)
        assertEquals(listOf(1L, 2L, 3L), read().changes.map { it.sequence })
        assertFalse(journal.stopped)
        assertStopsCounted(0)
    }

    @Test
    fun `a burst of records wakes the worker once, and a record handed over later wakes it again`() {
        val journal = createJournal()
        journal.handOver(OPENING, null)
        repeat(50) { journal.handOver(change(it + 1L), null) }
        assertEquals(1, executor.submitCount)

        executor.runCurrentlyBlocked()
        journal.handOver(change(51), null)
        assertEquals(2, executor.submitCount)

        executor.runCurrentlyBlocked()
        assertEquals(51, read().changes.size)
    }

    @Test
    fun `a worker that has shut down stops the journal, which is counted by whoever handed the record over`() {
        val pool = WorkerThreadPoolImpl(errorHandler)
        val worker = pool.backgroundWorker(Worker.Background.SessionPersistenceWorker)
        pool.close()
        val journal = createJournal(worker)

        // false is the one request to count the stop
        assertFalse(journal.handOver(OPENING, settlement(0)))
        assertTrue(journal.stopped)
        assertEquals(listOf(0L to false), settled)

        assertTrue(journal.handOver(change(1), settlement(1)))
        assertEquals(listOf(0L to false, 1L to false), settled)
        assertFalse(journalFile().exists())
        // the count is the caller's to make, so that it is made once whichever of the two sees the stop
        assertStopsCounted(0)
    }

    @Test
    fun `a worker that throws when asked stops the journal as one that has shut down does`() {
        val journal = createJournal(BackgroundWorker(ThrowingExecutor(executor)))

        assertFalse(journal.handOver(OPENING, settlement(0)))
        assertTrue(journal.stopped)
        assertEquals(listOf(0L to false), settled)
        assertFalse(journalFile().exists())
    }

    @Test
    fun `a record that cannot be appended stops the journal, is counted once and settles as not written`() {
        val journal = createJournal()
        journal.handOver(OPENING, null)
        journal.handOver(change(1), settlement(1))
        journal.handOver(change(2, value = "x".repeat(OVERSIZED_VALUE_LENGTH)), settlement(2))
        journal.handOver(change(3), settlement(3))
        executor.runCurrentlyBlocked()

        assertTrue(journal.stopped)
        assertEquals(listOf(1L to true, 2L to false, 3L to false), settled)
        assertStopsCounted(1)
        with(read()) {
            assertEquals(listOf(1L), changes.map { it.sequence })
            assertTrue(stopShown)
            assertNull(close)
        }
    }

    @Test
    fun `a settlement that throws is tracked and does not hold up the records behind it`() {
        val journal = createJournal()
        journal.handOver(OPENING, null)
        journal.handOver(change(1)) { error("receiver failed") }
        journal.handOver(change(2), settlement(2))
        executor.runCurrentlyBlocked()

        assertEquals(listOf(2L to true), settled)
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals(listOf(1L, 2L), read().changes.map { it.sequence })
    }

    private fun createJournal(worker: BackgroundWorker = BackgroundWorker(executor)): PartStateJournal {
        val target = SessionPartWriteTarget(lazyOf(sessionsDir), FakeClock()) { PART }
        return PartStateJournal(StateJournalWriter(target, errorHandler), worker, telemetryService, errorHandler)
    }

    private fun settlement(sequence: Long) = StateRecordSettlement { written -> settled += sequence to written }

    private fun change(sequence: Long, value: String = "value-$sequence") =
        StateJournalRecord.Change(sequence, 1_000 + sequence, "network", value, false, emptyList())

    private fun read(): DecodedStateJournal {
        val outcome = SessionReconstructionService(lazyOf(sessionsDir), errorHandler).readStateJournal(PART)
        return (outcome as StateJournalRead.Read).journal
    }

    private fun journalFile() = File(File(sessionsDir, PART.dirName), "state_journal.pb")

    private fun assertStopsCounted(expected: Int) =
        assertEquals(expected, telemetryService.appliedLimits.count { it.first == StateCount.JOURNAL_STOPPED.telemetryName })

    private class ThrowingExecutor(delegate: ScheduledExecutorService) : ScheduledExecutorService by delegate {
        override fun submit(task: Runnable?) = error("worker failed")
    }

    private companion object {
        // longer than a record may be, so the append is refused
        const val OVERSIZED_VALUE_LENGTH = 1_100_000

        val PART = SessionPartDirectory(
            timestamp = 1726739283136L,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        val OPENING = StateJournalRecord.Opening(
            processIdentifier = "process-1",
            sequence = 0,
            partStartTimeMs = 1_000,
            values = emptyList(),
            notInSessionCounts = emptyList(),
        )
    }
}
