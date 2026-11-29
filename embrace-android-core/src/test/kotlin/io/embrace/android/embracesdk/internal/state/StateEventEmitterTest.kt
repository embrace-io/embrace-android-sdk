package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecord
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.state.StateEventLogger
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class StateEventEmitterTest {

    private companion object {
        const val PROCESS_ID = "dddddddddddddddddddddddddddddddd"
        const val START_MS = 1_700_000_000_000L
    }

    private class RecordingLogger : Logger {

        val logs = mutableListOf<FakeLogRecord>()
        var failures = 0

        override fun enabled(context: Context?, severityNumber: SeverityNumber?, eventName: String?): Boolean = true

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long?,
            observedTimestamp: Long?,
            context: Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (AttributesMutator.() -> Unit)?,
        ) {
            if (failures > 0) {
                failures--
                error("the app's log processor failed")
            }
            val mutator = FakeAttributesMutator()
            attributes?.invoke(mutator)
            logs.add(
                FakeLogRecord(
                    eventName = eventName,
                    body = null,
                    timestamp = timestamp,
                    observedTimestamp = observedTimestamp,
                    context = context,
                    severityNumber = severityNumber,
                    severityText = severityText,
                    attributes = mutator.attributes,
                ),
            )
        }
    }

    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var logger: RecordingLogger
    private lateinit var emitter: StateEventEmitter

    @Before
    fun setUp() {
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        telemetry = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        logger = RecordingLogger()
        emitter = createEmitter()
    }

    private fun createEmitter(verbose: Boolean = false, maxWaiting: Int = MAX_WAITING_STATE_EVENTS) = StateEventEmitter(
        worker = BackgroundWorker(executor),
        logger = StateEventLogger({ logger }, { fakeOpenTelemetry(OtelSdkMode.REGULAR) }),
        clock = clock,
        verbose = verbose,
        processIdentifierProvider = { PROCESS_ID },
        telemetryService = telemetry,
        errorHandler = errorHandler,
        maxWaiting = maxWaiting,
    )

    private fun stateSnapshot(seq: Long, vararg values: Pair<String, StateValue>) = StateSnapshot.of(seq, values.toList())

    private fun change(
        seq: Long,
        name: String = "a",
        value: StateValue = StateValue("v$seq"),
        timeMs: Long = START_MS + seq,
        attributes: Map<String, String> = emptyMap(),
    ) = StateJournalRecord.Change(seq, timeMs, name, value, attributes)

    private fun StateEventEmitter.queue(
        progress: StateJournalProgress,
        ordinal: Int,
        change: StateJournalRecord.Change,
        previous: StateValue? = null,
        snapshot: StateSnapshot = stateSnapshot(change.seq, change.name to change.value),
    ) = onChange(progress, ordinal, change, snapshot, previous)

    private fun runWorker() {
        executor.runCurrentlyBlocked()
    }

    private fun told() {
        emitter.onJournalProgress()
        runWorker()
    }

    private fun seqsEmitted(): List<Any> = logger.logs.map { it.attributes.getValue("emb.app.state.seq") }

    @Test
    fun `an event queued after its record was written leaves without waiting for another write`() {
        val progress = StateJournalProgress()

        // the write finished, and said so, before the event was queued
        progress.appended = 1
        told()
        emitter.queue(progress, ordinal = 1, change = change(5))
        runWorker()

        assertEquals(listOf<Any>(5L), seqsEmitted())
        assertEquals(0, emitter.waitingCount())
    }

    @Test
    fun `an event queued for a journal that has already stopped is let go without waiting for another write`() {
        val progress = StateJournalProgress()
        progress.stopped = true
        emitter.queue(progress, ordinal = 3, change = change(5))
        runWorker()

        assertEquals(emptyList<FakeLogRecord>(), logger.logs)
        assertEquals(0, emitter.waitingCount())
    }

    @Test
    fun `nothing is emitted for a change until its record is on the device and the emitter was told`() {
        val progress = StateJournalProgress()
        emitter.queue(progress, ordinal = 2, change = change(5))
        assertEquals(1, emitter.waitingCount())

        // the write is held back
        progress.appended = 1
        told()
        assertEquals(emptyList<FakeLogRecord>(), logger.logs)
        assertEquals(1, emitter.waitingCount())

        // the record is on the device but nothing has said so
        progress.appended = 2
        runWorker()
        assertEquals(emptyList<FakeLogRecord>(), logger.logs)

        told()
        assertEquals(listOf<Any>(5L), seqsEmitted())
        assertEquals(0, emitter.waitingCount())
    }

    @Test
    fun `events are emitted in queue order, and an event waiting on its journal write delays those behind it`() {
        val first = StateJournalProgress()
        val second = StateJournalProgress()
        emitter.queue(first, ordinal = 2, change = change(1))
        emitter.queue(first, ordinal = 3, change = change(2))
        emitter.queue(second, ordinal = 2, change = change(3))
        second.appended = 2

        first.appended = 2
        told()
        assertEquals(listOf<Any>(1L), seqsEmitted())

        first.appended = 3
        told()
        assertEquals(listOf<Any>(1L, 2L, 3L), seqsEmitted())
    }

    @Test
    fun `no event is emitted when a part opens without any state values`() {
        val progress = StateJournalProgress()
        emitter.onPartOpened(progress, 1, START_MS, StateSnapshot.EMPTY)
        progress.appended = 1
        told()

        assertEquals(0, emitter.waitingCount())
        assertEquals(emptyList<FakeLogRecord>(), logger.logs)
    }

    @Test
    fun `a part that opens with values makes one snapshot event timed at the start of the part`() {
        val progress = StateJournalProgress()
        val values = stateSnapshot(5L, "a" to StateValue("one"), "b" to StateValue("two", generated = true))
        emitter.onPartOpened(progress, 1, START_MS, values)
        clock.tick(250)
        progress.appended = 1
        told()

        val record = logger.logs.single()
        assertEquals("emb.app.state.snapshot", record.eventName)
        assertEquals(START_MS.millisToNanos(), record.timestamp)
        assertEquals(clock.now().millisToNanos(), record.observedTimestamp)
        assertEquals(
            mapOf<String, Any>(
                "emb.type" to "state",
                "emb.app.state.seq" to 5L,
                "emb.entity.type" to "process",
                "emb.entity.id" to PROCESS_ID,
                "emb.app.state.value.a" to "one",
                "emb.app.state.value.b" to "two",
                "emb.app.state.value_type.b" to "system",
            ),
            record.attributes,
        )
    }

    @Test
    fun `a change event carries the change and what it replaced`() {
        val progress = StateJournalProgress()
        val changed = change(
            seq = 9,
            name = "net",
            value = StateValue("wifi", generated = true),
            timeMs = START_MS + 3,
            attributes = mapOf("reason" to "tap"),
        )
        emitter.queue(progress, 2, changed, previous = StateValue("cell", generated = true))
        clock.tick(400)
        progress.appended = 2
        told()

        val record = logger.logs.single()
        assertEquals("emb.app.state.change", record.eventName)
        assertEquals((START_MS + 3).millisToNanos(), record.timestamp)
        assertEquals(clock.now().millisToNanos(), record.observedTimestamp)
        assertEquals(
            mapOf<String, Any>(
                "reason" to "tap",
                "emb.type" to "state",
                "emb.app.state.seq" to 9L,
                "emb.entity.type" to "process",
                "emb.entity.id" to PROCESS_ID,
                "emb.app.state.name" to "net",
                "emb.app.state.new_value" to "wifi",
                "emb.app.state.new_value_type" to "system",
                "emb.app.state.previous_value" to "cell",
                "emb.app.state.previous_value_type" to "system",
            ),
            record.attributes,
        )
    }

    @Test
    fun `the first value of a state has no previous value and a plain value has no type`() {
        val progress = StateJournalProgress()
        emitter.queue(progress, 2, change(1, name = "net", value = StateValue("wifi")), previous = null)
        emitter.queue(progress, 3, change(2, name = "net", value = StateValue("cell")), previous = StateValue("wifi"))
        progress.appended = 3
        told()

        val (first, second) = logger.logs.map { it.attributes }
        assertTrue(first.keys.none { it.startsWith("emb.app.state.previous_value") })
        assertTrue("emb.app.state.new_value_type" !in first)
        assertEquals("wifi", second["emb.app.state.previous_value"])
        assertTrue("emb.app.state.previous_value_type" !in second)
    }

    @Test
    fun `where a change's own attribute has the key of one the emitter sets the emitter's value is sent`() {
        val progress = StateJournalProgress()
        val changed = change(
            seq = 4,
            name = "net",
            attributes = mapOf(
                "emb.app.state.name" to "spoofed",
                "emb.type" to "other",
                "emb.entity.id" to "other",
                "reason" to "tap",
            ),
        )
        emitter.queue(progress, 2, changed)
        progress.appended = 2
        told()

        val attributes = logger.logs.single().attributes
        assertEquals("net", attributes["emb.app.state.name"])
        assertEquals("state", attributes["emb.type"])
        assertEquals(PROCESS_ID, attributes["emb.entity.id"])
        assertEquals("tap", attributes["reason"])
    }

    @Test
    fun `a verbose event includes all state values as of the change, whereas a plain event omits them`() {
        val after = stateSnapshot(7L, "a" to StateValue("one"), "b" to StateValue("two", generated = true))
        val verbose = createEmitter(verbose = true)
        val progress = StateJournalProgress()
        verbose.queue(progress, 2, change(7, name = "a", value = StateValue("one")), snapshot = after)
        emitter.queue(progress, 3, change(7, name = "a", value = StateValue("one")), snapshot = after)
        progress.appended = 3
        verbose.onJournalProgress()
        emitter.onJournalProgress()
        runWorker()

        val (verboseEvent, plainEvent) = logger.logs.map { it.attributes }
        assertEquals("one", verboseEvent["emb.app.state.value.a"])
        assertEquals("two", verboseEvent["emb.app.state.value.b"])
        assertEquals("system", verboseEvent["emb.app.state.value_type.b"])
        assertTrue(plainEvent.keys.none { it.startsWith("emb.app.state.value") })
    }

    @Test
    fun `after a journal stops, events for already-appended records are emitted and later ones are dropped without being recorded`() {
        val stopping = StateJournalProgress()
        val next = StateJournalProgress()
        emitter.queue(stopping, 1, change(1))
        emitter.queue(stopping, 2, change(2))
        emitter.queue(stopping, 3, change(3))
        emitter.queue(next, 1, change(4))
        next.appended = 1

        stopping.appended = 1
        stopping.stopped = true
        told()

        assertEquals(listOf<Any>(1L, 4L), seqsEmitted())
        assertEquals(0, emitter.waitingCount())
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)
    }

    @Test
    fun `a change that finds as many events waiting as the bound is left out and counted but an opening never is`() {
        emitter = createEmitter(maxWaiting = 3)
        val first = StateJournalProgress()
        val second = StateJournalProgress()
        emitter.onPartOpened(first, 1, START_MS, stateSnapshot(1L, "a" to StateValue("one")))
        emitter.queue(first, 2, change(2))
        emitter.queue(first, 3, change(3))
        emitter.queue(first, 4, change(4))
        assertEquals(3, emitter.waitingCount())
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)

        told()
        assertEquals(listOf(StateEventEmitter.EVENT_LEFT_OUT to AppliedLimitType.DROP), telemetry.appliedLimits)
        assertEquals(3, emitter.waitingCount())

        emitter.onPartOpened(second, 1, START_MS + 10, stateSnapshot(4L, "a" to StateValue("four")))
        assertEquals(4, emitter.waitingCount())
        first.appended = 3
        second.appended = 1
        told()

        val names =
            listOf("emb.app.state.snapshot", "emb.app.state.change", "emb.app.state.change", "emb.app.state.snapshot")
        assertEquals(names, logger.logs.map { it.eventName })
        assertEquals(listOf<Any>(1L, 2L, 3L, 4L), seqsEmitted())
        assertEquals(1, telemetry.appliedLimits.size)
    }

    @Test
    fun `an event that fails to emit is counted and the events behind it still go`() {
        val progress = StateJournalProgress()
        emitter.queue(progress, 2, change(1))
        emitter.queue(progress, 3, change(2))
        emitter.queue(progress, 4, change(3))
        progress.appended = 4
        logger.failures = 1
        told()

        assertEquals(listOf<Any>(2L, 3L), seqsEmitted())
        assertEquals(listOf(StateEventEmitter.EVENT_LEFT_OUT to AppliedLimitType.DROP), telemetry.appliedLimits)
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals(0, emitter.waitingCount())
    }
}
