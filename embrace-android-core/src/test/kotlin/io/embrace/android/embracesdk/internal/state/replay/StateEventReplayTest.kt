package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOpenTelemetryLogger
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.logs.SdkLogMark
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class StateEventReplayTest {

    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var logger: FakeOpenTelemetryLogger
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler

    @Before
    fun setUp() {
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        logger = FakeOpenTelemetryLogger()
        telemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
    }

    @Test
    fun `events are emitted in order after their records settle`() {
        val replay = createReplay()
        val opened = replay.partOpened(PART_START_MS, OPENED)
        val first = checkNotNull(replay.changeListed(change(8, "network", "wan"), AFTER, "wifi", false))
        val second = checkNotNull(replay.changeListed(change(9, "network", "none"), AFTER, "wan", false))

        // a later record known to be written does not let its event past one still unknown
        second.settle(true)
        executor.runCurrentlyBlocked()
        assertTrue(logger.logs.isEmpty())

        opened.settle(true)
        executor.runCurrentlyBlocked()
        assertEquals(listOf(SNAPSHOT_EVENT), logger.logs.map { it.eventName })

        first.settle(true)
        executor.runCurrentlyBlocked()
        assertEquals(listOf(SNAPSHOT_EVENT, CHANGE_EVENT, CHANGE_EVENT), logger.logs.map { it.eventName })
        assertEquals(listOf(7L, 8L, 9L), logger.logs.map { it.attributes["emb.app.state.seq"] })
    }

    @Test
    fun `unwritten records are skipped without blocking the queue`() {
        val replay = createReplay()
        replay.partOpened(PART_START_MS, OPENED).settle(false)
        checkNotNull(replay.changeListed(change(8, "network", "wan"), AFTER, "wifi", false)).settle(false)
        checkNotNull(replay.changeListed(change(9, "network", "none"), AFTER, "wan", false)).settle(true)
        executor.runCurrentlyBlocked()

        assertEquals(listOf(9L), logger.logs.map { it.attributes["emb.app.state.seq"] })
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `change event attributes describe only the changed state`() {
        val replay = createReplay()
        val record =
            change(8, "screen-automatic", "Initializing", generated = true, attributes = listOf("frames", "12"), timeMs = 1_234)
        clock.setCurrentTime(5_000)
        checkNotNull(replay.changeListed(record, AFTER, "Home", false)).settle(true)
        executor.runCurrentlyBlocked()

        val event = logger.logs.single()
        assertEquals(CHANGE_EVENT, event.eventName)
        assertNull(event.body)
        assertEquals(1_234L.millisToNanos(), event.timestamp)
        assertEquals(5_000L.millisToNanos(), event.observedTimestamp)
        assertEquals(SeverityNumber.INFO, event.severityNumber)
        assertEquals(
            mapOf(
                "frames" to "12",
                "emb.type" to "state",
                "emb.app.state.seq" to 8L,
                "emb.entity.type" to "process",
                "emb.entity.id" to PROCESS,
                "emb.app.state.name" to "screen-automatic",
                "emb.app.state.new_value" to "Initializing",
                "emb.app.state.new_value_type" to "system",
                "emb.app.state.previous_value" to "Home",
            ),
            event.attributes,
        )
    }

    @Test
    fun `previous value attributes cover generated and absent values`() {
        val replay = createReplay()
        checkNotNull(replay.changeListed(change(8, "screen-automatic", "Home"), AFTER, "Initializing", true)).settle(true)
        checkNotNull(replay.changeListed(change(9, "power", "low"), AFTER, null, false)).settle(true)
        executor.runCurrentlyBlocked()

        with(logger.logs[0].attributes) {
            assertEquals("Initializing", this["emb.app.state.previous_value"])
            assertEquals("system", this["emb.app.state.previous_value_type"])
            assertFalse(containsKey("emb.app.state.new_value_type"))
        }
        with(logger.logs[1].attributes) {
            assertFalse(containsKey("emb.app.state.previous_value"))
            assertFalse(containsKey("emb.app.state.previous_value_type"))
        }
    }

    @Test
    fun `sdk attributes override colliding change attributes`() {
        val replay = createReplay()
        val record = change(8, "network", "wan", attributes = listOf("emb.type", "spoofed", "emb.entity.id", "other"))
        checkNotNull(replay.changeListed(record, AFTER, "wifi", false)).settle(true)
        executor.runCurrentlyBlocked()

        with(logger.logs.single().attributes) {
            assertEquals("state", this["emb.type"])
            assertEquals(PROCESS, this["emb.entity.id"])
        }
    }

    @Test
    fun `snapshot event lists all values at the part start time`() {
        val replay = createReplay()
        clock.setCurrentTime(5_000)
        replay.partOpened(PART_START_MS, OPENED).settle(true)
        executor.runCurrentlyBlocked()

        val event = logger.logs.single()
        assertEquals(SNAPSHOT_EVENT, event.eventName)
        assertEquals(PART_START_MS.millisToNanos(), event.timestamp)
        assertEquals(5_000L.millisToNanos(), event.observedTimestamp)
        assertEquals(
            mapOf(
                "emb.type" to "state",
                "emb.app.state.seq" to 7L,
                "emb.entity.type" to "process",
                "emb.entity.id" to PROCESS,
                "emb.app.state.value.network" to "wifi",
                "emb.app.state.value.screen-automatic" to "Initializing",
                "emb.app.state.value_type.screen-automatic" to "system",
            ),
            event.attributes,
        )
    }

    @Test
    fun `verbose mode adds the full post-change snapshot to change events`() {
        val replay = createReplay(showAllValues = true)
        checkNotNull(replay.changeListed(change(8, "network", "wan"), AFTER, "wifi", false)).settle(true)
        executor.runCurrentlyBlocked()

        with(logger.logs.single().attributes) {
            assertEquals("wan", this["emb.app.state.new_value"])
            assertEquals("wan", this["emb.app.state.value.network"])
            assertEquals("Home", this["emb.app.state.value.screen-automatic"])
            assertFalse(containsKey("emb.app.state.value_type.screen-automatic"))
        }
    }

    @Test
    fun `events are flagged app-only and use the root context`() {
        val replay = createReplay()
        replay.partOpened(PART_START_MS, OPENED).settle(true)
        executor.runCurrentlyBlocked()

        val mark = checkNotNull(SdkLogMark.from(checkNotNull(logger.logs.single().context)))
        assertTrue(mark.appReceiversOnly)
        assertFalse(mark.otherProcess)
    }

    @Test
    fun `queue limit drops change events but never snapshot events`() {
        val replay = createReplay()
        val waiting = (1..StateLimits.MAX_WAITING_EVENTS).map {
            checkNotNull(replay.changeListed(change(it.toLong(), "network", "v$it"), AFTER, null, false))
        }
        assertNull(replay.changeListed(change(2_000, "network", "left-out"), AFTER, null, false))
        val opened = replay.partOpened(PART_START_MS, OPENED)

        waiting.forEach { it.settle(true) }
        opened.settle(true)
        executor.runCurrentlyBlocked()
        assertEquals(StateLimits.MAX_WAITING_EVENTS + 1, logger.logs.size)
        assertEquals(SNAPSHOT_EVENT, logger.logs.last().eventName)

        // with those emitted there is room again
        assertNotNull(replay.changeListed(change(2_001, "network", "kept"), AFTER, null, false))
    }

    @Test
    fun `record handed to the logger no longer takes a place in the queue`() {
        lateinit var replay: StateReplay
        val offeredDuringEmit = mutableListOf<StateRecordSettlement?>()
        val offering = HookedLogger(logger) {
            if (offeredDuringEmit.isEmpty()) {
                offeredDuringEmit += replay.changeListed(change(2_001, "network", "during-emit"), AFTER, null, false)
            }
        }
        replay = createReplay(loggerSupplier = { offering })
        val waiting = (1..StateLimits.MAX_WAITING_EVENTS).map {
            checkNotNull(replay.changeListed(change(it.toLong(), "network", "v$it"), AFTER, null, false))
        }
        // full until the worker takes the first of them
        assertNull(replay.changeListed(change(2_000, "network", "left-out"), AFTER, null, false))

        waiting.forEach { it.settle(true) }
        executor.runCurrentlyBlocked()
        assertNotNull(offeredDuringEmit.single())
    }

    @Test
    fun `emit failure is counted and does not stop later events`() {
        val failing = FailingOnceLogger(logger)
        val replay = createReplay(loggerSupplier = { failing })
        listOf(8L, 9L).forEach {
            checkNotNull(replay.changeListed(change(it, "network", "v$it"), AFTER, null, false)).settle(true)
        }
        executor.runCurrentlyBlocked()

        assertEquals(listOf(9L), logger.logs.map { it.attributes["emb.app.state.seq"] })
        assertEquals(listOf(StateCount.CHANGE_EVENT.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertEquals(listOf(SdkErrorType.StateEventEmitFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `shutdown worker drops pending events quietly`() {
        val pool = WorkerThreadPoolImpl(errorHandler)
        val worker = pool.backgroundWorker(Worker.Background.StateReplayWorker)
        pool.close()
        val replay = createReplay(worker = worker)
        replay.partOpened(PART_START_MS, OPENED).settle(true)

        assertTrue(logger.logs.isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    private fun createReplay(
        worker: BackgroundWorker = BackgroundWorker(executor),
        loggerSupplier: () -> Logger = { logger },
        showAllValues: Boolean = false,
    ): StateReplay = StateEventReplay(
        worker = worker,
        loggerSupplier = loggerSupplier,
        clock = clock,
        processIdentifier = { PROCESS },
        showAllValues = showAllValues,
        telemetryService = telemetryService,
        errorHandler = errorHandler,
    )

    private fun change(
        sequence: Long,
        name: String,
        value: String,
        generated: Boolean = false,
        attributes: List<String> = emptyList(),
        timeMs: Long = 1_000 + sequence,
    ) = StateJournalRecord.Change(sequence, timeMs, name, value, generated, attributes)

    private fun StateRecordSettlement?.settle(written: Boolean) = checkNotNull(this).settle(written)

    /**
     * Throws from the first emit and hands every later one to [delegate].
     */
    private class FailingOnceLogger(private val delegate: Logger) : Logger by delegate {
        private var failed = false

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long,
            observedTimestamp: Long,
            context: io.opentelemetry.kotlin.context.Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (io.opentelemetry.kotlin.attributes.AttributesMutator.() -> Unit)?,
        ) {
            if (!failed) {
                failed = true
                error("receiver failed")
            }
            delegate.emit(body, eventName, timestamp, observedTimestamp, context, severityNumber, severityText, exception, attributes)
        }
    }

    /**
     * Runs [beforeEmit] inside every emit, as a log processor of the app's would run, and then hands the emit to
     * [delegate].
     */
    private class HookedLogger(private val delegate: Logger, private val beforeEmit: () -> Unit) : Logger by delegate {

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long,
            observedTimestamp: Long,
            context: io.opentelemetry.kotlin.context.Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (io.opentelemetry.kotlin.attributes.AttributesMutator.() -> Unit)?,
        ) {
            beforeEmit()
            delegate.emit(body, eventName, timestamp, observedTimestamp, context, severityNumber, severityText, exception, attributes)
        }
    }

    private companion object {
        const val PROCESS = "process-1"
        const val PART_START_MS = 900L
        const val SNAPSHOT_EVENT = "emb.app.state.snapshot"
        const val CHANGE_EVENT = "emb.app.state.change"

        val OPENED: StateSnapshot = StateSnapshot.of(
            sequence = 7,
            names = listOf("network", "screen-automatic"),
            values = listOf("wifi", "Initializing"),
            generated = listOf(false, true),
        )
        val AFTER: StateSnapshot = StateSnapshot.of(
            sequence = 8,
            names = listOf("network", "screen-automatic"),
            values = listOf("wan", "Home"),
            generated = listOf(false, false),
        )
    }
}
