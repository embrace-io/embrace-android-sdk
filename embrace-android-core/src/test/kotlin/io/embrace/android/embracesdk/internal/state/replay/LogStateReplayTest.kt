package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOpenTelemetryLogger
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.AppReceiversOnly
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class LogStateReplayTest {

    private val clock = FakeClock(currentTime = EMITTED_AT_MS)
    private val logger = FakeOpenTelemetryLogger()
    private val telemetry = FakeInternalTelemetryService()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Test
    fun `a change is replayed as an event with what changed and what it was before`() {
        val replay = replay()
        val event = change(sequence = 42, name = "network", text = "none", previous = value("wifi"))

        replay.onChange(event)
        event.onSettled(written = true)

        with(logger.logs.single()) {
            assertEquals(StateAttributes.CHANGE_EVENT_NAME, eventName)
            assertNull(body)
            assertEquals(CHANGED_AT_MS * 1_000_000, timestamp)
            assertEquals(EMITTED_AT_MS * 1_000_000, observedTimestamp)
            assertEquals(SeverityNumber.INFO, severityNumber)
            assertEquals("INFO", severityText)
            assertEquals(
                mapOf<String, Any>(
                    "emb.type" to "state",
                    StateAttributes.SEQUENCE to 42L,
                    StateAttributes.ENTITY_TYPE to "process",
                    StateAttributes.ENTITY_ID to PROCESS,
                    StateAttributes.STATE_NAME to "network",
                    StateAttributes.NEW_VALUE to "none",
                    StateAttributes.PREVIOUS_VALUE to "wifi",
                ),
                attributes,
            )
        }
    }

    @Test
    fun `the context of the emit call has a key that sets the event apart`() {
        val replay = replay()
        val event = change(sequence = 1)

        replay.onChange(event)
        event.onSettled(written = true)

        assertEquals(true, checkNotNull(logger.logs.single().context).get(AppReceiversOnly.KEY))
    }

    @Test
    fun `a state's first change has no value before it and a generated value is marked`() {
        val replay = replay()
        val first = change(sequence = 1, text = "unknown", generated = true, previous = null)
        val second = change(sequence = 2, text = "home", previous = StateValue.of("unknown", generated = true))

        replay.onChange(first)
        replay.onChange(second)
        first.onSettled(written = true)
        second.onSettled(written = true)

        with(logger.logs[0].attributes) {
            assertEquals("system", get(StateAttributes.NEW_VALUE_TYPE))
            assertFalse(containsKey(StateAttributes.PREVIOUS_VALUE))
            assertFalse(containsKey(StateAttributes.PREVIOUS_VALUE_TYPE))
        }
        with(logger.logs[1].attributes) {
            assertFalse(containsKey(StateAttributes.NEW_VALUE_TYPE))
            assertEquals("unknown", get(StateAttributes.PREVIOUS_VALUE))
            assertEquals("system", get(StateAttributes.PREVIOUS_VALUE_TYPE))
        }
    }

    @Test
    fun `a change's own attributes are sent as text, but for one under a key the event itself sets`() {
        val replay = replay()
        val event = change(
            sequence = 1,
            attributes = mapOf(
                "frames.slow" to "3",
                "emb.type" to "forged",
                StateAttributes.ENTITY_TYPE to "forged",
                StateAttributes.ENTITY_ID to "forged",
                "log.record.uid" to "forged",
            ),
        )

        replay.onChange(event)
        event.onSettled(written = true)

        with(logger.logs.single().attributes) {
            assertEquals("3", get("frames.slow"))
            assertEquals("state", get("emb.type"))
            assertEquals("process", get(StateAttributes.ENTITY_TYPE))
            assertEquals(PROCESS, get(StateAttributes.ENTITY_ID))
            assertFalse(containsKey("log.record.uid"))
        }
    }

    @Test
    fun `a change shows every state's value after it only where values are shown`() {
        val after = snapshot(2, "network" to value("none"), "screen" to StateValue.of("home", generated = true))
        val shown = replay(showsValues = true)
        val event = change(sequence = 2, snapshot = after)
        shown.onChange(event)
        event.onSettled(written = true)

        with(logger.logs.single().attributes) {
            assertEquals("none", get(StateAttributes.VALUE_PREFIX + "network"))
            assertEquals("home", get(StateAttributes.VALUE_PREFIX + "screen"))
            assertEquals("system", get(StateAttributes.VALUE_TYPE_PREFIX + "screen"))
        }

        logger.logs.clear()
        val numbersOnly = replay(showsValues = false)
        val other = change(sequence = 2, snapshot = after)
        numbersOnly.onChange(other)
        other.onSettled(written = true)

        assertTrue(logger.logs.single().attributes.keys.none { it.startsWith(StateAttributes.VALUE_PREFIX) })
    }

    @Test
    fun `a part that opens with values is replayed as one event with every value and the number it opened at`() {
        val replay = replay(showsValues = false)
        val event = PendingStateEvent.PartStart(
            partStartMs = PART_START_MS,
            snapshot = snapshot(7, "network" to value("wifi"), "screen" to StateValue.of("home", generated = true)),
        )

        replay.onPartStart(event)
        event.onSettled(written = true)

        with(logger.logs.single()) {
            assertEquals(StateAttributes.SNAPSHOT_EVENT_NAME, eventName)
            assertEquals(PART_START_MS * 1_000_000, timestamp)
            assertEquals(EMITTED_AT_MS * 1_000_000, observedTimestamp)
            assertEquals(
                mapOf<String, Any>(
                    "emb.type" to "state",
                    StateAttributes.SEQUENCE to 7L,
                    StateAttributes.ENTITY_TYPE to "process",
                    StateAttributes.ENTITY_ID to PROCESS,
                    StateAttributes.VALUE_PREFIX + "network" to "wifi",
                    StateAttributes.VALUE_TYPE_PREFIX + "screen" to "system",
                    StateAttributes.VALUE_PREFIX + "screen" to "home",
                ),
                attributes,
            )
        }
    }

    @Test
    fun `no event goes out before its record is written, nor ahead of one that still waits`() {
        val replay = replay()
        val first = change(sequence = 1)
        val second = change(sequence = 2)
        replay.onChange(first)
        replay.onChange(second)
        assertTrue(logger.logs.isEmpty())

        second.onSettled(written = true)
        assertTrue(logger.logs.isEmpty())

        first.onSettled(written = true)
        assertEquals(listOf(1L, 2L), emittedNumbers())
    }

    @Test
    fun `a record settled before its event is queued still has its event emitted`() {
        val replay = replay()
        val event = change(sequence = 1)
        event.onSettled(written = true)

        replay.onChange(event)

        assertEquals(listOf(1L), emittedNumbers())
    }

    @Test
    fun `a change whose record was not written has no event while those queued after it are still emitted`() {
        val replay = replay()
        val dropped = change(sequence = 1)
        val written = change(sequence = 2)
        replay.onChange(dropped)
        replay.onChange(written)

        dropped.onSettled(written = false)
        written.onSettled(written = true)

        assertEquals(listOf(2L), emittedNumbers())
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a change is left out once as many events wait as may, and a part's opening event never is`() {
        val replay = replay(maxWaiting = 2)
        val waiting = listOf(change(sequence = 1), change(sequence = 2))
        waiting.forEach { assertTrue(replay.onChange(it)) }

        assertFalse(replay.onChange(change(sequence = 3)))
        val opening = PendingStateEvent.PartStart(PART_START_MS, snapshot(3, "network" to value("wifi")))
        replay.onPartStart(opening)

        // an event counts as waiting until the worker takes it, so room is made as the first two go out
        waiting.forEach { it.onSettled(written = true) }
        assertTrue(replay.onChange(change(sequence = 4)))
        opening.onSettled(written = true)

        assertEquals(listOf(1L, 2L, 3L), emittedNumbers())
        assertEquals(StateAttributes.SNAPSHOT_EVENT_NAME, logger.logs.last().eventName)
    }

    @Test
    fun `an event whose emit call throws is counted and reported while those queued after it are still emitted`() {
        val failing = FailingOnceLogger(logger)
        val replay = replay(logger = failing)
        val lost = change(sequence = 1)
        val sent = change(sequence = 2)
        replay.onChange(lost)
        replay.onChange(sent)

        lost.onSettled(written = true)
        sent.onSettled(written = true)

        assertEquals(listOf(2L), emittedNumbers())
        assertEquals(listOf(StateCount.CHANGE_EVENT.telemetryName), telemetry.appliedLimits.map { it.first })
        assertEquals(listOf(SdkErrorType.StateReplayEmitFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `events reported and settled on other threads go out singly and in queue order`() {
        val emitter = Executors.newSingleThreadScheduledExecutor()
        val settler = Executors.newSingleThreadExecutor()
        try {
            val replay = replay(worker = BackgroundWorker(emitter), maxWaiting = Int.MAX_VALUE)
            val settled = CountDownLatch(EVENTS.toInt())
            for (sequence in 1L..EVENTS) {
                val event = change(sequence = sequence)
                replay.onChange(event)
                // records are written by another thread than the one that reports, as the journal's worker is
                settler.execute {
                    event.onSettled(written = true)
                    settled.countDown()
                }
            }
            assertTrue(settled.await(10, TimeUnit.SECONDS))
            emitter.submit {}.get(10, TimeUnit.SECONDS)

            assertEquals((1L..EVENTS).toList(), emittedNumbers())
        } finally {
            emitter.shutdownNow()
            settler.shutdownNow()
        }
    }

    private fun replay(
        showsValues: Boolean = false,
        maxWaiting: Int = LogStateReplay.MAX_WAITING_EVENTS,
        logger: Logger = this.logger,
        worker: BackgroundWorker = BackgroundWorker(BlockingScheduledExecutorService(blockingMode = false)),
    ) = LogStateReplay(
        worker = worker,
        logger = { logger },
        processIdentifier = { PROCESS },
        clock = clock,
        showsValues = showsValues,
        telemetry = telemetry,
        errorHandler = errorHandler,
        maxWaiting = maxWaiting,
    )

    private fun emittedNumbers(): List<Any?> = synchronized(logger) {
        logger.logs.map { it.attributes[StateAttributes.SEQUENCE] }
    }

    private fun change(
        sequence: Long,
        name: String = "network",
        text: String = "wifi",
        generated: Boolean = false,
        previous: StateValue? = null,
        attributes: Map<String, String> = emptyMap(),
        snapshot: StateSnapshot = snapshot(sequence, name to StateValue.of(text, generated)),
    ) = PendingStateEvent.Change(
        record = StateJournalRecord.Change(sequence, CHANGED_AT_MS, name, StateValue.of(text, generated), attributes),
        snapshot = snapshot,
        previous = previous,
    )

    private fun value(text: String) = StateValue.of(text, generated = false)

    private fun snapshot(sequence: Long, vararg values: Pair<String, StateValue>): StateSnapshot =
        DeadProcessStamp.of(sequence, linkedMapOf(*values), emptySet()).snapshot

    /**
     * Throws for the first record it is asked to emit, and emits every later one.
     */
    private class FailingOnceLogger(private val delegate: FakeOpenTelemetryLogger) : Logger by delegate {
        private var failed = false

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long,
            observedTimestamp: Long,
            context: Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (AttributesMutator.() -> Unit)?,
        ) {
            if (!failed) {
                failed = true
                error("emit failed")
            }
            delegate.emit(body, eventName, timestamp, observedTimestamp, context, severityNumber, severityText, exception, attributes)
        }
    }

    private companion object {
        const val PROCESS = "cccccccccccccccccccccccccccccccc"
        const val CHANGED_AT_MS = 1_700_000_000_500L
        const val PART_START_MS = 1_700_000_000_000L
        const val EMITTED_AT_MS = 1_700_000_001_000L
        const val EVENTS = 2_000L
    }
}
