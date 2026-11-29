package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.JournalTicket
import io.embrace.android.embracesdk.internal.state.StateJournal
import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.logging.data.LogRecordData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs on opentelemetry-kotlin's regular (pure Kotlin) implementation, with the real logger and a worker that is drained manually.
 */
internal class StateReplayEmitterTest {

    private lateinit var state: StateFixture
    private lateinit var pipeline: StatePipeline
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var emitter: StateReplayEmitter
    private val realExecutors = mutableListOf<ExecutorService>()

    @Before
    fun setup() {
        state = StateFixture()
        pipeline = StatePipeline(state, StateRendering.ASSOCIATION)
        executor = BlockingScheduledExecutorService(blockingMode = true)
        emitter = emitter()
    }

    @After
    fun tearDown() {
        realExecutors.forEach { it.shutdownNow() }
    }

    @Test
    fun `an event waits until its record is appended`() {
        val ticket = JournalTicket(change(1))
        emitter.onChange(ticket, change(1), null, snapshot(1))

        executor.runCurrentlyBlocked()
        assertTrue(emitted().isEmpty())

        ticket.outcome = JournalTicket.APPENDED
        emitter.onJournalProgress()
        executor.runCurrentlyBlocked()
        assertEquals(1, emitted().size)
    }

    @Test
    fun `events go in sequence order and one waiting for its append holds back later ones`() {
        val first = JournalTicket(change(1))
        val second = JournalTicket(change(2))
        emitter.onChange(first, change(1), null, snapshot(1))
        emitter.onChange(second, change(2), null, snapshot(2))

        second.outcome = JournalTicket.APPENDED
        emitter.onJournalProgress()
        executor.runCurrentlyBlocked()
        assertTrue(emitted().isEmpty())

        first.outcome = JournalTicket.APPENDED
        emitter.onJournalProgress()
        executor.runCurrentlyBlocked()
        assertEquals(listOf(1L, 2L), emitted().map { it.attributes[StateNames.SEQ] })
    }

    @Test
    fun `an event whose record was refused is dropped and later events still go`() {
        val refused = JournalTicket(change(1)).also { it.outcome = JournalTicket.REFUSED }
        val appended = JournalTicket(change(2)).also { it.outcome = JournalTicket.APPENDED }
        emitter.onChange(refused, change(1), null, snapshot(1))
        emitter.onChange(appended, change(2), null, snapshot(2))

        executor.runCurrentlyBlocked()

        assertEquals(listOf(2L), emitted().map { it.attributes[StateNames.SEQ] })
    }

    @Test
    fun `a change event past the queue limit is refused, and accepted again once the queue drains`() {
        emitter = emitter(maxWaiting = 3)
        val tickets = (1L..3L).map { JournalTicket(change(it)) }
        tickets.forEach { assertTrue(emitter.onChange(it, change(it.record.seq()), null, snapshot(it.record.seq()))) }

        assertFalse(emitter.onChange(JournalTicket(change(4)), change(4), null, snapshot(4)))

        tickets.forEach { it.outcome = JournalTicket.APPENDED }
        emitter.onJournalProgress()
        executor.runCurrentlyBlocked()
        assertEquals(3, emitted().size)
        assertTrue(emitter.onChange(appended(5), change(5), null, snapshot(5)))
    }

    @Test
    fun `a snapshot event is never refused, even past the queue limit`() {
        emitter = emitter(maxWaiting = 1)
        val waiting = JournalTicket(change(1))
        assertTrue(emitter.onChange(waiting, change(1), null, snapshot(1)))
        assertFalse(emitter.onChange(JournalTicket(change(2)), change(2), null, snapshot(2)))

        emitter.onPartOpen(appended(0), START_MS, snapshot(1))
        emitter.onPartOpen(appended(0), START_MS, snapshot(1))
        // the snapshot events queue behind the pending change, and none is dropped
        waiting.outcome = JournalTicket.APPENDED
        emitter.onJournalProgress()
        executor.runCurrentlyBlocked()

        assertEquals(
            listOf(StateNames.CHANGE_EVENT_NAME, StateNames.SNAPSHOT_EVENT_NAME, StateNames.SNAPSHOT_EVENT_NAME),
            emitted().map { it.eventName },
        )
    }

    @Test
    fun `an emit that throws does not stop the next`() {
        var calls = 0
        emitter = StateReplayEmitter(
            worker = BackgroundWorker(executor),
            otelSupplier = {
                if (calls++ == 0) error("first emit fails") else pipeline.sdk
            },
            clock = state.clock,
            processIdentifierSupplier = { PROCESS_ID },
            rendering = StateRendering.ASSOCIATION,
        )
        emitter.onChange(appended(1), change(1), null, snapshot(1))
        emitter.onChange(appended(2), change(2), null, snapshot(2))

        executor.runCurrentlyBlocked()

        assertEquals(listOf(2L), emitted().map { it.attributes[StateNames.SEQ] })
    }

    @Test
    fun `a change event carries the change, the previous value and the process`() {
        val change = JournalRecord.Change(
            seq = 5,
            timeMs = CHANGE_MS,
            name = "screen",
            value = StateValue.of("Settings"),
            attributes = mapOf("reason" to "tap", "emb.type" to "spoofed", StateNames.ENTITY_ID to "spoofed"),
        )
        state.clock.setCurrentTime(OBSERVED_MS)

        emitter.onChange(appended(5), change, StateValue.of("Home"), snapshot(5))
        executor.runCurrentlyBlocked()

        val event = emitted().single()
        assertEquals(StateNames.CHANGE_EVENT_NAME, event.eventName)
        assertEquals(CHANGE_MS.millisToNanos(), event.timestamp)
        assertEquals(OBSERVED_MS.millisToNanos(), event.observedTimestamp)
        with(event.attributes) {
            assertEquals(5L, get(StateNames.SEQ))
            assertEquals("screen", get(StateNames.NAME))
            assertEquals("Settings", get(StateNames.NEW_VALUE))
            assertEquals("Home", get(StateNames.PREVIOUS_VALUE))
            assertEquals(EmbType.State.value, get(EmbType.State.key))
            assertEquals("process", get(StateNames.ENTITY_TYPE))
            assertEquals(PROCESS_ID, get(StateNames.ENTITY_ID))
            assertEquals("tap", get("reason"))
            assertTrue(keys.none { it.startsWith(StateNames.VALUE_PREFIX) })
        }
    }

    @Test
    fun `a first change has no previous value and a generated value is marked`() {
        val change = JournalRecord.Change(1, CHANGE_MS, "mode", StateValue.of("auto", system = true), emptyMap())

        emitter.onChange(appended(1), change, null, snapshot(1))
        executor.runCurrentlyBlocked()

        with(emitted().single().attributes) {
            assertFalse(containsKey(StateNames.PREVIOUS_VALUE))
            assertEquals("auto", get(StateNames.NEW_VALUE))
            assertEquals("system", get(StateNames.NEW_VALUE_TYPE))
        }
    }

    @Test
    fun `the verbose rendering adds every state's value after the change to a change event`() {
        emitter = emitter(rendering = StateRendering.VERBOSE)
        val snapshot = StateSnapshot.of(
            3,
            listOf("screen" to StateValue.of("Settings"), "mode" to StateValue.of("auto", system = true)),
        )

        emitter.onChange(appended(3), change(3), StateValue.of("Home"), snapshot)
        executor.runCurrentlyBlocked()

        with(emitted().single().attributes) {
            assertEquals("Settings", get("${StateNames.VALUE_PREFIX}screen"))
            assertEquals("auto", get("${StateNames.VALUE_PREFIX}mode"))
            assertEquals("system", get("${StateNames.VALUE_TYPE_PREFIX}mode"))
        }
    }

    @Test
    fun `a snapshot event carries every value, with the part start as its time and the creation time as observed time`() {
        val snapshot = StateSnapshot.of(
            4,
            listOf("screen" to StateValue.of("Home"), "mode" to StateValue.of("auto", system = true)),
        )
        emitter.onPartOpen(appended(0), START_MS, snapshot)
        state.clock.setCurrentTime(OBSERVED_MS)
        executor.runCurrentlyBlocked()

        val event = emitted().single()
        assertEquals(StateNames.SNAPSHOT_EVENT_NAME, event.eventName)
        assertEquals(START_MS.millisToNanos(), event.timestamp)
        assertEquals(OBSERVED_MS.millisToNanos(), event.observedTimestamp)
        with(event.attributes) {
            assertEquals(4L, get(StateNames.SEQ))
            assertEquals("Home", get("${StateNames.VALUE_PREFIX}screen"))
            assertEquals("auto", get("${StateNames.VALUE_PREFIX}mode"))
            assertEquals("system", get("${StateNames.VALUE_TYPE_PREFIX}mode"))
            assertEquals(EmbType.State.value, get(EmbType.State.key))
            assertEquals(PROCESS_ID, get(StateNames.ENTITY_ID))
        }
    }

    @Test
    fun `change events are named log records that reach app exporters and are never stored`() {
        state.replayTo(emitter)
        val journal = AppendingJournal()
        state.recorder.beginJournal(journal, state.clock.now())
        state.set("screen", "Home", timeMs = state.clock.now())
        state.set("screen", "Settings", timeMs = state.clock.now())
        executor.runCurrentlyBlocked()

        val events = emitted()
        assertEquals(listOf(StateNames.CHANGE_EVENT_NAME, StateNames.CHANGE_EVENT_NAME), events.map { it.eventName })
        assertEquals(listOf(1L, 2L), events.map { it.attributes[StateNames.SEQ] })
        assertEquals(2, pipeline.logProcessor.processedLogBodies.size)
        assertEquals(0, pipeline.logSink.storedLogCount())
    }

    @Test
    fun `events are emitted one at a time on the worker in the order they were queued`() {
        val real = Executors.newSingleThreadScheduledExecutor { Thread(it, "state-replay-test") }.also { realExecutors.add(it) }
        emitter = StateReplayEmitter(
            worker = BackgroundWorker(real),
            otelSupplier = { pipeline.sdk },
            clock = state.clock,
            processIdentifierSupplier = { PROCESS_ID },
            rendering = StateRendering.ASSOCIATION,
        )
        val tickets = (1L..300L).map { JournalTicket(change(it)) }
        tickets.forEach { emitter.onChange(it, change(it.record.seq()), null, snapshot(it.record.seq())) }

        // appends complete from another thread, last first, while the worker is running
        val settler = Thread {
            tickets.reversed().forEach {
                it.outcome = JournalTicket.APPENDED
                emitter.onJournalProgress()
            }
        }
        settler.start()
        settler.join()
        real.submit {}.get(10, TimeUnit.SECONDS)

        assertEquals((1L..300L).toList(), emitted().map { it.attributes[StateNames.SEQ] })
        assertEquals(setOf("state-replay-test"), pipeline.emitThreads.toSet())
    }

    private fun emitted(): List<LogRecordData> = pipeline.logExporter.exportedLogs.toList()

    private fun emitter(
        maxWaiting: Int = StateReplayEmitter.MAX_WAITING_EVENTS,
        rendering: StateRendering = StateRendering.ASSOCIATION,
        sdk: OtelSdkWrapper = pipeline.sdk,
    ) = StateReplayEmitter(
        worker = BackgroundWorker(executor),
        otelSupplier = { sdk },
        clock = state.clock,
        processIdentifierSupplier = { PROCESS_ID },
        rendering = rendering,
        maxWaiting = maxWaiting,
    )

    private fun change(seq: Long) = JournalRecord.Change(seq, CHANGE_MS, "screen", StateValue.of("value-$seq"), emptyMap())

    private fun snapshot(seq: Long) = StateSnapshot.of(seq, listOf("screen" to StateValue.of("value-$seq")))

    private fun appended(seq: Long) = JournalTicket(change(seq)).also { it.outcome = JournalTicket.APPENDED }

    private fun JournalRecord.seq(): Long = (this as JournalRecord.Change).seq

    private class AppendingJournal : StateJournal {
        override val stopped: Boolean = false
        override fun append(
            record: JournalRecord,
        ): JournalTicket = JournalTicket(record).also { it.outcome = JournalTicket.APPENDED }
    }

    private companion object {
        const val PROCESS_ID = "launch-id"
        const val START_MS = 1_700_000_000_000L
        const val CHANGE_MS = 1_700_000_100_000L
        const val OBSERVED_MS = 1_700_000_200_000L
    }
}
