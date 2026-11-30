package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.StateEventSink
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateJournalSink
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.RejectedExecutionException

/**
 * The relay is driven here by a real recorder, with a journal whose progress the test moves by hand.
 */
internal class StateEventRelayTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var recorder: StateRecorder
    private lateinit var events: RecordingEvents
    private lateinit var relay: StateEventRelay
    private val busy = StateDeclaration("busy", 5000)
    private val quiet = StateDeclaration("quiet", 100)

    @Before
    fun setUp() {
        clock = FakeClock(START_MS)
        telemetry = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        executor = BlockingScheduledExecutorService(clock, false)
        events = RecordingEvents()
        recorder = StateRecorder(clock, telemetry)
        relay = StateEventRelay(BackgroundWorker(executor), events, telemetry, errorHandler)
        recorder.replaySink = relay
        listOf(busy, quiet).forEach(recorder::onDeclaration)
    }

    @Test
    fun `an event leaves only once its entry is on disk and in the order the entries were made`() {
        report(quiet, "before")
        val journal = HeldJournal()
        recorder.openJournal(journal, START_MS)
        report(busy, "a")
        report(quiet, "b")
        assertEquals(emptyList<String>(), events.seen)
        assertEquals(3, relay.waitingCount())

        // only the opening and the first change have been written
        journal.written(1)
        assertEquals(listOf("snapshot:$START_MS:1", "change:busy:null->a:2"), events.seen)
        assertEquals(1, relay.waitingCount())

        journal.written(2)
        assertEquals("change:quiet:before->b:3", events.seen.last())
        assertEquals(0, relay.waitingCount())
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)
    }

    @Test
    fun `opening a journal while no state has a value queues no opening event`() {
        val journal = HeldJournal()
        recorder.openJournal(journal, START_MS)
        report(busy, "a")
        journal.written(1)
        assertEquals(listOf("change:busy:null->a:1"), events.seen)
    }

    @Test
    fun `with the queue full a change gets no event and is counted while an opening event is still queued`() {
        report(quiet, "before")
        val first = HeldJournal()
        recorder.openJournal(first, START_MS)
        // the snapshot and 999 changes wait, which is as many as may
        repeat(999) { report(busy, "v$it") }
        assertEquals(1000, relay.waitingCount())

        // three more changes find the queue full
        repeat(3) { report(busy, "late$it") }
        assertEquals(1000, relay.waitingCount())

        // the next part's snapshot queues past the limit
        val second = HeldJournal()
        recorder.openJournal(second, START_MS + 1)
        assertEquals(1001, relay.waitingCount())
        report(busy, "still left out")
        assertEquals(1001, relay.waitingCount())

        // the first part's entries are all written, its last being the one that ended it. Its events leave before the second's
        first.written(1004)
        assertEquals(1000, events.seen.size)
        assertEquals("change:busy:v997->v998:1000", events.seen.last())
        assertEquals(1, relay.waitingCount())
        second.written(0)
        assertEquals("snapshot:${START_MS + 1}:1003", events.seen.last())

        // every change that was left out is counted, and nothing that was not
        assertEquals(List(4) { EVENT_LEFT_OUT to AppliedLimitType.DROP }, telemetry.appliedLimits)

        // with room again, a change gets its event
        report(busy, "kept")
        second.written(2)
        assertEquals("change:busy:still left out->kept:1005", events.seen.last())
    }

    @Test
    fun `an event that cannot be emitted is counted as left out and tracked and the next one still leaves`() {
        val journal = HeldJournal()
        recorder.openJournal(journal, START_MS)
        report(busy, "a")
        report(busy, "b")
        events.failure = IllegalStateException("the app's receiver threw")
        journal.written(1)
        events.failure = null
        journal.written(2)

        assertEquals(listOf("change:busy:a->b:2"), events.seen)
        assertEquals(listOf(EVENT_LEFT_OUT to AppliedLimitType.DROP), telemetry.appliedLimits)
        assertEquals(SdkErrorType.StateEventEmitFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `events for entries that were not written before the journal stopped are dropped without another count`() {
        report(quiet, "before")
        val journal = HeldJournal()
        recorder.openJournal(journal, START_MS)
        report(busy, "written")
        report(busy, "not written")
        journal.written(1)
        journal.progress.markStopped()
        relay.onJournalProgress()

        assertEquals(listOf("snapshot:$START_MS:1", "change:busy:null->written:2"), events.seen)
        assertEquals(0, relay.waitingCount())
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)

        // a later part's events are not held up by the one that stopped
        val next = HeldJournal()
        recorder.openJournal(next, START_MS + 5)
        next.written(0)
        assertEquals("snapshot:${START_MS + 5}:3", events.seen.last())
    }

    @Test
    fun `a journal that stops as an entry is handed over lets go of the events behind it`() {
        val journal = HeldJournal()
        recorder.openJournal(journal, START_MS)
        report(busy, "a")
        journal.failure = RejectedExecutionException()
        report(busy, "b")

        assertTrue(journal.progress.stopped)
        assertEquals(emptyList<String>(), events.seen)
        assertEquals(0, relay.waitingCount())
        assertEquals(listOf(JOURNAL_STOPPED to AppliedLimitType.DROP), telemetry.appliedLimits)
    }

    @Test
    fun `nothing is thrown at whoever reports a change once the worker has shut down`() {
        val journal = HeldJournal()
        recorder.openJournal(journal, START_MS)
        executor.shutdownNow()
        report(busy, "a")
        journal.written(1)
        assertEquals(emptyList<String>(), events.seen)
    }

    private fun report(declaration: StateDeclaration, value: String) {
        recorder.onUpdate(StateUpdate(declaration, value, false, clock.now()))
    }

    /**
     * A journal that takes every entry and says an entry is on disk only when the test does.
     */
    private inner class HeldJournal : StateJournalSink {
        override val progress = StateJournalProgress()
        var failure: Throwable? = null

        override fun append(ordinal: Int, record: StateJournalRecord) {
            failure?.let { throw it }
        }

        fun written(upToOrdinal: Int) {
            progress.writtenOrdinal = upToOrdinal
            relay.onJournalProgress()
        }
    }

    private class RecordingEvents : StateEventSink {
        val seen = ArrayList<String>()
        var failure: Throwable? = null

        override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot) {
            failure?.let { throw it }
            seen.add("change:${change.name}:${previous?.text}->${change.value.text}:${after.sequence}")
        }

        override fun emitSnapshot(startTimeMs: Long, snapshot: StateSnapshot) {
            failure?.let { throw it }
            seen.add("snapshot:$startTimeMs:${snapshot.sequence}")
        }
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        const val EVENT_LEFT_OUT = "state_change_event"
        const val JOURNAL_STOPPED = "state_journal_stopped"
    }
}
