package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCountingTelemetryService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeStateEventEmitter
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class StateReplayQueueTest {

    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var telemetry: FakeCountingTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var emitter: FakeStateEventEmitter

    @Before
    fun setUp() {
        executor = BlockingScheduledExecutorService(blockingMode = false)
        telemetry = FakeCountingTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        emitter = FakeStateEventEmitter()
    }

    @Test
    fun `events are emitted after their record resolves as written, in sequence order`() {
        val queue = queue(includeValues = true)
        val open = open(sequence = 3)
        val first = change(4, "a")
        val second = change(5, "b")
        queue.onPartOpened(open)
        assertTrue(queue.onChange(first, snapshot(4), StateValue.of("z")))
        assertTrue(queue.onChange(second, snapshot(5), null))

        // the later record settling first releases nothing, since the ones ahead of it are still unwritten
        second.resolve(true)
        assertTrue(emitter.emitted.isEmpty())
        open.resolve(true)
        assertEquals(listOf("snapshot 3"), emitter.emitted)
        first.resolve(true)
        assertEquals(listOf("snapshot 3", "change 4 z 4", "change 5 null 5"), emitter.emitted)
    }

    @Test
    fun `an empty open record and an unwritten record produce no event`() {
        val queue = queue(includeValues = false)
        val empty = StateJournalRecord.Open(0, StateSnapshot.EMPTY, emptyList())
        queue.onPartOpened(empty)
        empty.resolve(true)
        assertTrue(emitter.emitted.isEmpty())

        val lost = change(1, "a")
        val kept = change(2, "b")
        queue.onChange(lost, snapshot(1), null)
        queue.onChange(kept, snapshot(2), null)
        lost.resolve(false)
        kept.resolve(true)

        // the association rendering keeps no values with a waiting event
        assertEquals(listOf("change 2 null null"), emitter.emitted)
        assertEquals(0, telemetry.count(StateCounts.EVENT_LEFT_OUT))
    }

    @Test
    fun `onChange returns false when the queue is at capacity while onPartOpened always enqueues`() {
        val queue = queue(includeValues = false, maxWaiting = 2)
        val held = (1..2).map { change(it.toLong(), "v$it") }
        held.forEach { assertTrue(queue.onChange(it, snapshot(it.sequence), null)) }

        assertFalse(queue.onChange(change(3, "v3"), snapshot(3), null))
        val open = open(sequence = 3)
        queue.onPartOpened(open)

        (held + open).forEach { it.resolve(true) }
        assertEquals(listOf("change 1 null null", "change 2 null null", "snapshot 3"), emitter.emitted)

        // emitting frees the capacity again
        assertTrue(queue.onChange(change(4, "v4"), snapshot(4), null))
    }

    @Test
    fun `an emitter exception is reported and later events are still emitted`() {
        emitter.failOn = "bad"
        val queue = queue(includeValues = false)
        val bad = change(1, "bad")
        val good = change(2, "good")
        queue.onChange(bad, snapshot(1), null)
        queue.onChange(good, snapshot(2), null)
        bad.resolve(true)
        good.resolve(true)

        assertEquals(listOf("change 2 null null"), emitter.emitted)
        assertEquals(1, telemetry.count(StateCounts.EVENT_LEFT_OUT))
        assertEquals(SdkErrorType.StateReplayFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `resolving a record returns immediately while the worker is blocked`() {
        executor.blockingMode = true
        val queue = queue(includeValues = false)
        val record = change(1, "a")
        queue.onChange(record, snapshot(1), null)
        record.resolve(true)
        assertTrue(emitter.emitted.isEmpty())

        executor.runCurrentlyBlocked()
        assertEquals(1, emitter.emitted.size)
    }

    @Test
    fun `events offered on one thread and resolved on another are emitted once each in sequence order`() {
        val real = Executors.newSingleThreadScheduledExecutor()
        val queue = StateReplayQueue(
            worker = BackgroundWorker(real),
            emitter = emitter,
            telemetryService = telemetry,
            errorHandler = errorHandler,
            includeValues = false,
            maxWaiting = RACE_EVENTS.toInt(),
        )
        val records = (1L..RACE_EVENTS).map { change(it, "v$it") }
        val offered = LinkedBlockingQueue<StateJournalRecord.Change>()
        val resolver = thread {
            repeat(records.size) { checkNotNull(offered.poll(10, TimeUnit.SECONDS)).resolve(true) }
        }
        records.forEach { record ->
            assertTrue(queue.onChange(record, snapshot(record.sequence), null))
            offered.add(record)
        }
        resolver.join()
        real.submit {}.get(10, TimeUnit.SECONDS)

        // every emitted event gave its place back, so the full capacity is free again
        val later = (RACE_EVENTS + 1..2 * RACE_EVENTS).map { change(it, "v$it") }
        later.forEach { assertTrue(queue.onChange(it, snapshot(it.sequence), null)) }
        real.shutdown()
        assertTrue(real.awaitTermination(10, TimeUnit.SECONDS))

        assertEquals(records.map { "change ${it.sequence} null null" }, emitter.emitted)
    }

    private fun queue(includeValues: Boolean, maxWaiting: Int = StateReplayQueue.MAX_WAITING_EVENTS) = StateReplayQueue(
        worker = BackgroundWorker(executor),
        emitter = emitter,
        telemetryService = telemetry,
        errorHandler = errorHandler,
        includeValues = includeValues,
        maxWaiting = maxWaiting,
    )

    private fun change(sequence: Long, value: String) =
        StateJournalRecord.Change(sequence, 0L, "network", StateValue.of(value), emptyList())

    private fun open(sequence: Long) = StateJournalRecord.Open(0L, snapshot(sequence), emptyList())

    private fun snapshot(sequence: Long) = StateSnapshot.of(sequence, listOf("network"), listOf(StateValue.of("x")))

    private companion object {
        const val RACE_EVENTS = 2_000L
    }
}
