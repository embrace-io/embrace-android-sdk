package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class StateReplayTest {

    private lateinit var executor: ScheduledExecutorService
    private lateinit var logger: RecordingLogger
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler

    @Before
    fun setUp() {
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, WORKER_THREAD) }
        logger = RecordingLogger()
        telemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `an event waits until its record is settled as written`() {
        val replay = createReplay()
        val snapshotEvent =
            checkNotNull(replay.queueSnapshot(opening(2, network("wifi")), snapshot(2, network("wifi"))))
        val changeEvent = queueChange(replay, change(3, "network", "none"), previous = network("wifi"))
        awaitWorker()
        assertTrue(logger.events.isEmpty())

        snapshotEvent.settle(true)
        awaitWorker()
        assertEquals(listOf(StateAttributeKeys.SNAPSHOT_EVENT_NAME), logger.events.map { it.eventName })

        changeEvent.settle(true)
        awaitWorker()
        assertEquals(2, logger.events.size)
    }

    @Test
    fun `snapshot event attributes and timestamp`() {
        val replay = createReplay()
        val opening = opening(5, network("wifi"), StateEntry("screen", "Main", true))
        checkNotNull(replay.queueSnapshot(opening, snapshot(5, network("wifi"), StateEntry("screen", "Main", true)))).settle(true)
        awaitWorker()

        val event = logger.events.single()
        assertEquals(StateAttributeKeys.SNAPSHOT_EVENT_NAME, event.eventName)
        assertEquals(PART_START_MS.millisToNanos(), event.timestamp)
        assertEquals(0L, event.observedTimestamp)
        assertEquals(SeverityNumber.INFO, event.severityNumber)
        assertEquals("INFO", event.severityText)
        assertNull(event.body)
        assertEquals(true, event.context?.get(StateContextKeys.APP_ONLY_RECORD))
        assertEquals(true, event.context?.get(StateContextKeys.SDK_LOG))
        assertEquals(
            mapOf(
                "emb.type" to "state",
                StateAttributeKeys.SEQ to 5L,
                StateAttributeKeys.ENTITY_TYPE to "process",
                StateAttributeKeys.ENTITY_ID to PROCESS_ID,
                StateAttributeKeys.VALUE_PREFIX + "network" to "wifi",
                StateAttributeKeys.VALUE_TYPE_PREFIX + "screen" to "system",
                StateAttributeKeys.VALUE_PREFIX + "screen" to "Main",
            ),
            event.attributes,
        )
    }

    @Test
    fun `an opening with no values queues no event`() {
        val replay = createReplay()

        assertNull(replay.queueSnapshot(opening(0), StateSnapshot.EMPTY))
    }

    @Test
    fun `association change event attributes`() {
        val replay = createReplay()
        val change = change(7, "network", "none", timeMs = 4_000)
        replay.queueChange(change, snapshot(7, network("none"), StateEntry("screen", "Main", false)), network("wifi"))?.settle(true)
        awaitWorker()

        val event = logger.events.single()
        assertEquals(StateAttributeKeys.CHANGE_EVENT_NAME, event.eventName)
        assertEquals(4_000L.millisToNanos(), event.timestamp)
        assertEquals(
            mapOf(
                "emb.type" to "state",
                StateAttributeKeys.SEQ to 7L,
                StateAttributeKeys.ENTITY_TYPE to "process",
                StateAttributeKeys.ENTITY_ID to PROCESS_ID,
                StateAttributeKeys.NAME to "network",
                StateAttributeKeys.NEW_VALUE to "none",
                StateAttributeKeys.PREVIOUS_VALUE to "wifi",
            ),
            event.attributes,
        )
    }

    @Test
    fun `verbose change event includes the full snapshot`() {
        val replay = createReplay(verbose = true)
        val change = change(7, "network", "none")
        replay.queueChange(change, snapshot(7, network("none"), StateEntry("screen", "Main", false)), network("wifi"))?.settle(true)
        awaitWorker()

        val attributes = logger.events.single().attributes
        assertEquals("none", attributes[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertEquals("Main", attributes[StateAttributeKeys.VALUE_PREFIX + "screen"])
        assertEquals("wifi", attributes[StateAttributeKeys.PREVIOUS_VALUE])
    }

    @Test
    fun `generated values are typed and a first change has no previous value`() {
        val replay = createReplay()
        val first = change(1, "power", "normal", generated = true)
        replay.queueChange(first, snapshot(1, StateEntry("power", "normal", true)), null)?.settle(true)
        val second = change(2, "power", "low")
        replay.queueChange(second, snapshot(2, StateEntry("power", "low", false)), StateEntry("power", "normal", true))?.settle(true)
        awaitWorker()

        val (firstEvent, secondEvent) = logger.events.map { it.attributes }
        assertEquals("system", firstEvent[StateAttributeKeys.NEW_VALUE_TYPE])
        assertFalse(firstEvent.containsKey(StateAttributeKeys.PREVIOUS_VALUE))
        assertFalse(firstEvent.containsKey(StateAttributeKeys.PREVIOUS_VALUE_TYPE))
        assertFalse(secondEvent.containsKey(StateAttributeKeys.NEW_VALUE_TYPE))
        assertEquals("normal", secondEvent[StateAttributeKeys.PREVIOUS_VALUE])
        assertEquals("system", secondEvent[StateAttributeKeys.PREVIOUS_VALUE_TYPE])
    }

    @Test
    fun `SDK keys override declared change attributes`() {
        val replay = createReplay()
        val change = change(
            3,
            "screen",
            "Cart",
            attributes = mapOf("frames.slow" to "4", "emb.type" to "mine", StateAttributeKeys.SEQ to "100"),
        )
        replay.queueChange(change, snapshot(3, StateEntry("screen", "Cart", false)), StateEntry("screen", "Main", false))?.settle(true)
        awaitWorker()

        val attributes = logger.events.single().attributes
        assertEquals("4", attributes["frames.slow"])
        assertEquals("state", attributes["emb.type"])
        assertEquals(3L, attributes[StateAttributeKeys.SEQ])
    }

    @Test
    fun `events settled behind one still waiting go out in sequence once it is settled`() {
        val replay = createReplay()
        val events = (3L..5L).map { queueChange(replay, change(it, "network", "value-$it")) }
        events[1].settle(true)
        events[2].settle(true)
        awaitWorker()
        assertTrue(logger.events.isEmpty())

        events[0].settle(true)
        awaitWorker()
        assertEquals(listOf(3L, 4L, 5L), logger.sequenceNumbers())
    }

    @Test
    fun `an event whose record was dropped is let go uncounted and holds back nothing`() {
        val replay = createReplay()
        val dropped = queueChange(replay, change(3, "network", "none"))
        val written = queueChange(replay, change(4, "network", "wifi"))
        written.settle(true)
        dropped.settle(false)
        awaitWorker()

        assertEquals(listOf(4L), logger.sequenceNumbers())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `an event is emitted when its record is settled as written after its hand-over failed`() {
        val replay = createReplay()
        // the recorder learned the hand-over failed, and a write already under way then appended the record
        val event = queueChange(replay, change(3, "network", "none"))
        val nextPart = checkNotNull(replay.queueSnapshot(opening(3, network("none")), snapshot(3, network("none"))))
        nextPart.settle(true)
        awaitWorker()
        assertTrue(logger.events.isEmpty())

        event.settle(true)
        awaitWorker()
        assertEquals(
            listOf(StateAttributeKeys.CHANGE_EVENT_NAME, StateAttributeKeys.SNAPSHOT_EVENT_NAME),
            logger.events.map { it.eventName },
        )
    }

    @Test
    fun `only the first settle of an event counts`() {
        val replay = createReplay()
        val event = queueChange(replay, change(3, "network", "none"))
        event.settle(false)
        event.settle(true)
        awaitWorker()

        assertTrue(logger.events.isEmpty())
    }

    @Test
    fun `events of an earlier part drain before a later part's`() {
        val replay = createReplay()
        val ended = queueChange(replay, change(3, "network", "none"), previous = network("wifi"))
        val opening = checkNotNull(replay.queueSnapshot(opening(3, network("none")), snapshot(3, network("none"))))
        val next = queueChange(replay, change(4, "network", "wifi"), previous = network("none"))
        opening.settle(true)
        next.settle(true)
        awaitWorker()
        assertTrue(logger.events.isEmpty())

        ended.settle(true)
        awaitWorker()
        assertEquals(
            listOf(StateAttributeKeys.CHANGE_EVENT_NAME, StateAttributeKeys.SNAPSHOT_EVENT_NAME, StateAttributeKeys.CHANGE_EVENT_NAME),
            logger.events.map { it.eventName },
        )
        assertEquals(listOf(3L, 3L, 4L), logger.sequenceNumbers())
    }

    @Test
    fun `a drain the worker cancels is scheduled again at the next settle`() {
        executor.shutdownNow()
        executor = CancelFirstExecutor()
        val replay = createReplay()
        queueChange(replay, change(1, "network", "wifi")).settle(true)
        queueChange(replay, change(2, "network", "none")).settle(true)
        awaitWorker()

        assertEquals(listOf(1L, 2L), logger.sequenceNumbers())
    }

    @Test
    fun `queue bound drops and counts change events but admits snapshots`() {
        val replay = createReplay(maxWaitingEvents = 2)
        val opening = checkNotNull(replay.queueSnapshot(opening(2, network("wifi")), snapshot(2, network("wifi"))))
        val kept = queueChange(replay, change(3, "network", "none"))
        assertNull(replay.queueChange(change(4, "network", "wifi"), snapshot(4, network("wifi")), null))
        val nextOpening = checkNotNull(replay.queueSnapshot(opening(4, network("wifi")), snapshot(4, network("wifi"))))

        listOf(opening, kept, nextOpening).forEach { it.settle(true) }
        awaitWorker()

        assertEquals(listOf(2L, 3L, 4L), logger.sequenceNumbers())
        assertEquals(
            listOf(StateAttributeKeys.SNAPSHOT_EVENT_NAME, StateAttributeKeys.CHANGE_EVENT_NAME, StateAttributeKeys.SNAPSHOT_EVENT_NAME),
            logger.events.map { it.eventName },
        )
        assertEquals(listOf(StateDropCount.CHANGE_EVENT.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
    }

    @Test
    fun `settled events queued behind a busy worker count toward the bound`() {
        val replay = createReplay(maxWaitingEvents = 3)
        val release = CountDownLatch(1)
        executor.submit { release.await(WAIT_SECONDS, TimeUnit.SECONDS) }

        (1L..4L).forEach { seq ->
            replay.queueChange(change(seq, "network", "value-$seq"), snapshot(seq, network("value-$seq")), null)?.settle(true)
        }
        release.countDown()
        awaitWorker()

        assertEquals(listOf(1L, 2L, 3L), logger.sequenceNumbers())
        assertEquals(1, telemetryService.appliedLimits.size)
    }

    @Test
    fun `an event that fails to emit is counted and reported and the next goes`() {
        logger.failOnSequence = 3
        val replay = createReplay()
        val snapshotEvent =
            checkNotNull(replay.queueSnapshot(opening(3, network("wifi")), snapshot(3, network("wifi"))))
        val change = queueChange(replay, change(4, "network", "none"))
        snapshotEvent.settle(true)
        change.settle(true)
        awaitWorker()

        // the snapshot event failed, and is counted as a change event is
        assertEquals(listOf(4L), logger.sequenceNumbers())
        assertEquals(listOf(StateDropCount.CHANGE_EVENT.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
        assertEquals(SdkErrorType.StateChangeEventFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `worker that refuses work loses events quietly`() {
        val replay = createReplay()
        executor.shutdownNow()
        queueChange(replay, change(1, "network", "wifi")).settle(true)

        assertTrue(logger.events.isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a reporter does not wait while the worker is held in an app's processor`() {
        val replay = createReplay()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        logger.onEmit = {
            entered.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        queueChange(replay, change(1, "network", "wifi")).settle(true)
        assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS))

        val queued = CountDownLatch(1)
        Thread {
            queueChange(replay, change(2, "network", "none")).settle(true)
            queued.countDown()
        }.start()
        val queuedWhileHeld = queued.await(WAIT_SECONDS, TimeUnit.SECONDS)
        release.countDown()
        awaitWorker()

        assertTrue(queuedWhileHeld)
        assertEquals(listOf(1L, 2L), logger.sequenceNumbers())
    }

    @Test
    fun `concurrent reporters produce events in sequence order on the worker`() {
        val replay = createReplay()
        val recorderLock = Any()
        val writeQueue = LinkedBlockingQueue<StateJournalEntry>()
        var seq = 0L
        val reporters = Executors.newFixedThreadPool(REPORTER_THREADS)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val writing = writer.submit {
                repeat(REPORTER_THREADS * CHANGES_PER_THREAD) {
                    writeQueue.take().settle(true)
                }
            }
            val reporting = (1..REPORTER_THREADS).map { thread ->
                reporters.submit {
                    repeat(CHANGES_PER_THREAD) { index ->
                        synchronized(recorderLock) {
                            seq++
                            val change = change(seq, "state-$thread", "value-$index")
                            val entry = replay.queueChange(change, snapshot(seq, StateEntry("state-$thread", "value-$index", false)), null)
                            writeQueue.put(checkNotNull(entry))
                        }
                    }
                }
            }
            reporting.forEach { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
            writing.get(WAIT_SECONDS, TimeUnit.SECONDS)
            awaitWorker()
        } finally {
            reporters.shutdownNow()
            writer.shutdownNow()
        }

        assertEquals((1L..REPORTER_THREADS * CHANGES_PER_THREAD.toLong()).toList(), logger.sequenceNumbers())
        assertEquals(setOf(WORKER_THREAD), logger.events.map { it.threadName }.toSet())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    private fun queueChange(replay: StateReplay, change: StateJournalRecord.Change, previous: StateEntry? = null): StateJournalEntry =
        checkNotNull(replay.queueChange(change, snapshot(change.seq, StateEntry(change.name, change.value, change.generated)), previous))

    private fun createReplay(verbose: Boolean = false, maxWaitingEvents: Int = 1000) = StateReplay(
        loggerProvider = { logger },
        worker = BackgroundWorker(executor),
        processIdentifierProvider = { PROCESS_ID },
        verbose = verbose,
        telemetryService = telemetryService,
        errorHandler = errorHandler,
        maxWaitingEvents = maxWaitingEvents,
    )

    // tasks run in order on the single worker thread, so this returns once every drain submitted before it has finished
    private fun awaitWorker() {
        if (!executor.isShutdown) {
            executor.submit {}.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun network(value: String) = StateEntry("network", value, false)

    private fun snapshot(seq: Long, vararg entries: StateEntry) = StateSnapshot(seq, entries.toList(), seq)

    private fun opening(seq: Long, vararg entries: StateEntry) =
        StateJournalRecord.Opening("test-process", seq, PART_START_MS, entries.toList(), emptyMap())

    private fun change(
        seq: Long,
        name: String,
        value: String,
        timeMs: Long = seq,
        generated: Boolean = false,
        attributes: Map<String, String> = emptyMap(),
    ) = StateJournalRecord.Change(seq, timeMs, name, value, generated, attributes)

    /**
     * Hands back its first task already canceled, as the SDK's pool does once shut down, and runs the rest.
     */
    private class CancelFirstExecutor : ScheduledThreadPoolExecutor(1) {
        private var canceledOne = false

        override fun submit(task: Runnable): Future<*> {
            if (canceledOne) {
                return super.submit(task)
            }
            canceledOne = true
            return FutureTask(task, Unit).apply { cancel(false) }
        }
    }

    private class EmittedEvent(
        val eventName: String?,
        val body: Any?,
        val timestamp: Long,
        val observedTimestamp: Long,
        val context: Context?,
        val severityNumber: SeverityNumber?,
        val severityText: String?,
        val attributes: Map<String, Any>,
        val threadName: String,
    )

    private class RecordingLogger : Logger {

        val events = CopyOnWriteArrayList<EmittedEvent>()

        @Volatile
        var failOnSequence: Long? = null

        @Volatile
        var onEmit: () -> Unit = {}

        fun sequenceNumbers(): List<Long> = events.map { it.attributes[StateAttributeKeys.SEQ] as Long }

        override fun enabled(context: Context?, severityNumber: SeverityNumber?, eventName: String?): Boolean = true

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
            onEmit()
            val container = FakeAttributesMutator()
            attributes?.invoke(container)
            if (container.attributes[StateAttributeKeys.SEQ] == failOnSequence) {
                error("emit failed")
            }
            events += EmittedEvent(
                eventName = eventName,
                body = body,
                timestamp = timestamp,
                observedTimestamp = observedTimestamp,
                context = context,
                severityNumber = severityNumber,
                severityText = severityText,
                attributes = container.attributes,
                threadName = Thread.currentThread().name,
            )
        }
    }

    private companion object {
        const val PROCESS_ID = "process-id"
        const val PART_START_MS = 1_000L
        const val WORKER_THREAD = "state-replay-test"
        const val REPORTER_THREADS = 4
        const val CHANGES_PER_THREAD = 100
        const val WAIT_SECONDS = 10L
    }
}
