package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class StateReplayQueueTest {

    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var telemetry: CountingTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var emitted: MutableList<String>
    private var failOn: String? = null

    private val emitter = object : StateEventEmitter {
        override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot?) {
            if (change.value.text == failOn) {
                error("receiver failed")
            }
            emitted.add("change ${change.sequence} ${previous?.text} ${after?.sequence}")
        }

        override fun emitSnapshot(open: StateJournalRecord.Open) {
            emitted.add("snapshot ${open.sequence}")
        }
    }

    @Before
    fun setUp() {
        executor = BlockingScheduledExecutorService(blockingMode = false)
        telemetry = CountingTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        emitted = mutableListOf()
        failOn = null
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
        assertEquals(3, queue.waitingCount)

        // the later record settling first releases nothing, since the ones ahead of it are still unwritten
        second.resolve(true)
        assertTrue(emitted.isEmpty())
        open.resolve(true)
        assertEquals(listOf("snapshot 3"), emitted)
        first.resolve(true)
        assertEquals(listOf("snapshot 3", "change 4 z 4", "change 5 null 5"), emitted)
        assertEquals(0, queue.waitingCount)
    }

    @Test
    fun `an empty open record and an unwritten record produce no event`() {
        val queue = queue(includeValues = false)
        queue.onPartOpened(StateJournalRecord.Open(0, StateSnapshot.EMPTY, emptyList()))
        assertEquals(0, queue.waitingCount)

        val lost = change(1, "a")
        val kept = change(2, "b")
        queue.onChange(lost, snapshot(1), null)
        queue.onChange(kept, snapshot(2), null)
        lost.resolve(false)
        kept.resolve(true)

        // the association rendering keeps no values with a waiting event
        assertEquals(listOf("change 2 null null"), emitted)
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
        assertEquals(3, queue.waitingCount)

        (held + open).forEach { it.resolve(true) }
        assertEquals(listOf("change 1 null null", "change 2 null null", "snapshot 3"), emitted)
    }

    @Test
    fun `an emitter exception is reported and later events are still emitted`() {
        failOn = "bad"
        val queue = queue(includeValues = false)
        val bad = change(1, "bad")
        val good = change(2, "good")
        queue.onChange(bad, snapshot(1), null)
        queue.onChange(good, snapshot(2), null)
        bad.resolve(true)
        good.resolve(true)

        assertEquals(listOf("change 2 null null"), emitted)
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
        assertTrue(emitted.isEmpty())
        assertEquals(1, queue.waitingCount)

        executor.runCurrentlyBlocked()
        assertEquals(1, emitted.size)
    }

    @Test
    fun `a listener added after resolution is called at once`() {
        val record = change(1, "a")
        record.resolve(false)
        record.resolve(true)
        var outcome: Boolean? = null
        record.onResolved { outcome = it }
        assertNotNull(outcome)
        assertFalse(checkNotNull(outcome))

        val unsettled = change(2, "b")
        var later: Boolean? = null
        unsettled.onResolved { later = it }
        assertNull(later)
        unsettled.resolve(true)
        assertTrue(checkNotNull(later))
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
            maxWaiting = Int.MAX_VALUE,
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
        real.shutdown()
        assertTrue(real.awaitTermination(10, TimeUnit.SECONDS))

        assertEquals(records.map { "change ${it.sequence} null null" }, emitted)
        assertEquals(0, queue.waitingCount)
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
