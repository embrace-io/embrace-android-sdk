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
import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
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
    private val journal = TestJournal()
    private val nextJournal = TestJournal()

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
    fun `nothing is emitted before the journal reports an append`() {
        val replay = createReplay()
        val opening = opening(2, network("wifi"))
        replay.onJournalOpened(journal, opening, snapshot(2, network("wifi")))
        val change = change(3, "network", "none")
        replay.onChange(journal, change, snapshot(3, network("none")), network("wifi"))
        awaitWorker()
        assertTrue(logger.events.isEmpty())

        replay.onAppended(journal, opening)
        awaitWorker()
        assertEquals(listOf(StateAttributeKeys.SNAPSHOT_EVENT_NAME), logger.events.map { it.eventName })

        replay.onAppended(journal, change)
        awaitWorker()
        assertEquals(2, logger.events.size)
    }

    @Test
    fun `snapshot event attributes and timestamp`() {
        val replay = createReplay()
        val opening = opening(5, network("wifi"), StateEntry("screen", "Main", true))
        replay.onJournalOpened(journal, opening, snapshot(5, network("wifi"), StateEntry("screen", "Main", true)))
        replay.onAppended(journal, opening)
        awaitWorker()

        val event = logger.events.single()
        assertEquals(StateAttributeKeys.SNAPSHOT_EVENT_NAME, event.eventName)
        assertEquals(PART_START_MS.millisToNanos(), event.timestamp)
        assertEquals(0L, event.observedTimestamp)
        assertEquals(SeverityNumber.INFO, event.severityNumber)
        assertEquals("INFO", event.severityText)
        assertNull(event.body)
        assertEquals(true, event.context?.get(StateContextKeys.APP_ONLY_RECORD))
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
    fun `empty opening emits nothing`() {
        val replay = createReplay()
        val opening = opening(0)
        replay.onJournalOpened(journal, opening, StateSnapshot.EMPTY)
        replay.onAppended(journal, opening)
        awaitWorker()

        assertTrue(logger.events.isEmpty())
    }

    @Test
    fun `association change event attributes`() {
        val replay = createReplay()
        val change = change(7, "network", "none", timeMs = 4_000)
        replay.onChange(journal, change, snapshot(7, network("none"), StateEntry("screen", "Main", false)), network("wifi"))
        replay.onAppended(journal, change)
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
        replay.onChange(journal, change, snapshot(7, network("none"), StateEntry("screen", "Main", false)), network("wifi"))
        replay.onAppended(journal, change)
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
        replay.onChange(journal, first, snapshot(1, StateEntry("power", "normal", true)), null)
        val second = change(2, "power", "low")
        replay.onChange(journal, second, snapshot(2, StateEntry("power", "low", false)), StateEntry("power", "normal", true))
        replay.onAppended(journal, second)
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
        replay.onChange(journal, change, snapshot(3, StateEntry("screen", "Cart", false)), StateEntry("screen", "Main", false))
        replay.onAppended(journal, change)
        awaitWorker()

        val attributes = logger.events.single().attributes
        assertEquals("4", attributes["frames.slow"])
        assertEquals("state", attributes["emb.type"])
        assertEquals(3L, attributes[StateAttributeKeys.SEQ])
    }

    @Test
    fun `one append releases every event up to its record`() {
        val replay = createReplay()
        val changes = (3L..5L).map { change(it, "network", "value-$it") }
        changes.forEach { replay.onChange(journal, it, snapshot(it.seq, network(it.value)), null) }
        replay.onAppended(journal, changes.last())
        awaitWorker()

        assertEquals(listOf(3L, 4L, 5L), logger.sequenceNumbers())
    }

    @Test
    fun `a limit record releases the changes before it`() {
        val replay = createReplay()
        val change = change(3, "network", "none")
        replay.onChange(journal, change, snapshot(3, network("none")), null)
        replay.onAppended(journal, StateJournalRecord.Limit("network", 100, 4, 0))
        awaitWorker()

        assertEquals(listOf(3L), logger.sequenceNumbers())
    }

    @Test
    fun `events of an earlier journal drain before a later journal's`() {
        val replay = createReplay()
        val ended = change(3, "network", "none")
        replay.onChange(journal, ended, snapshot(3, network("none")), network("wifi"))
        val opening = opening(3, network("none"))
        replay.onJournalOpened(nextJournal, opening, snapshot(3, network("none")))
        val next = change(4, "network", "wifi")
        replay.onChange(nextJournal, next, snapshot(4, network("wifi")), network("none"))

        replay.onAppended(nextJournal, next)
        awaitWorker()
        assertTrue(logger.events.isEmpty())

        replay.onAppended(journal, StateJournalRecord.Close(3, 0, emptyList(), null))
        awaitWorker()
        assertEquals(
            listOf(StateAttributeKeys.CHANGE_EVENT_NAME, StateAttributeKeys.SNAPSHOT_EVENT_NAME, StateAttributeKeys.CHANGE_EVENT_NAME),
            logger.events.map { it.eventName },
        )
        assertEquals(listOf(3L, 3L, 4L), logger.sequenceNumbers())
    }

    @Test
    fun `stop drops unappended events of that journal without counting`() {
        val replay = createReplay()
        val kept = change(3, "network", "none")
        replay.onChange(journal, kept, snapshot(3, network("none")), null)
        replay.onChange(journal, change(4, "network", "wifi"), snapshot(4, network("wifi")), null)
        replay.onChange(journal, change(5, "network", "none"), snapshot(5, network("none")), null)
        replay.onAppended(journal, kept)
        replay.onStopped(journal)
        val opening = opening(5, network("none"))
        replay.onJournalOpened(nextJournal, opening, snapshot(5, network("none")))
        replay.onAppended(nextJournal, opening)
        awaitWorker()

        assertEquals(listOf(3L, 5L), logger.sequenceNumbers())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `an event handed over after its record was appended goes out at once`() {
        val replay = createReplay()
        val change = change(3, "network", "none")
        replay.onAppended(journal, change)
        replay.onChange(journal, change, snapshot(3, network("none")), null)
        awaitWorker()

        assertEquals(listOf(3L), logger.sequenceNumbers())
    }

    @Test
    fun `an event handed over after its journal stopped is dropped and holds back no later journal`() {
        val replay = createReplay()
        replay.onStopped(journal)
        replay.onChange(journal, change(3, "network", "none"), snapshot(3, network("none")), null)
        val opening = opening(3, network("none"))
        replay.onJournalOpened(nextJournal, opening, snapshot(3, network("none")))
        replay.onAppended(nextJournal, opening)
        awaitWorker()

        assertEquals(listOf(StateAttributeKeys.SNAPSHOT_EVENT_NAME), logger.events.map { it.eventName })
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `a drain the worker cancels is scheduled again at the next append`() {
        executor.shutdownNow()
        executor = CancelFirstExecutor()
        val replay = createReplay()
        val first = change(1, "network", "wifi")
        replay.onChange(journal, first, snapshot(1, network("wifi")), null)
        replay.onAppended(journal, first)
        val second = change(2, "network", "none")
        replay.onChange(journal, second, snapshot(2, network("none")), null)
        replay.onAppended(journal, second)
        awaitWorker()

        assertEquals(listOf(1L, 2L), logger.sequenceNumbers())
    }

    @Test
    fun `queue bound drops and counts change events but admits snapshots`() {
        val replay = createReplay(maxWaitingEvents = 2)
        val opening = opening(2, network("wifi"))
        replay.onJournalOpened(journal, opening, snapshot(2, network("wifi")))
        val kept = change(3, "network", "none")
        replay.onChange(journal, kept, snapshot(3, network("none")), null)
        replay.onChange(journal, change(4, "network", "wifi"), snapshot(4, network("wifi")), null)
        val nextOpening = opening(4, network("wifi"))
        replay.onJournalOpened(nextJournal, nextOpening, snapshot(4, network("wifi")))

        replay.onAppended(journal, StateJournalRecord.Close(4, 0, emptyList(), null))
        replay.onAppended(nextJournal, nextOpening)
        awaitWorker()

        assertEquals(listOf(2L, 3L, 4L), logger.sequenceNumbers())
        assertEquals(
            listOf(StateAttributeKeys.SNAPSHOT_EVENT_NAME, StateAttributeKeys.CHANGE_EVENT_NAME, StateAttributeKeys.SNAPSHOT_EVENT_NAME),
            logger.events.map { it.eventName },
        )
        assertEquals(listOf(StateDropCount.CHANGE_EVENT.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
    }

    @Test
    fun `appended events queued behind a busy worker count toward the bound`() {
        val replay = createReplay(maxWaitingEvents = 3)
        val release = CountDownLatch(1)
        executor.submit { release.await(5, TimeUnit.SECONDS) }

        (1L..4L).forEach { seq ->
            val change = change(seq, "network", "value-$seq")
            replay.onChange(journal, change, snapshot(seq, network("value-$seq")), null)
            replay.onAppended(journal, change)
        }
        release.countDown()
        awaitWorker()

        assertEquals(listOf(1L, 2L, 3L), logger.sequenceNumbers())
        assertEquals(1, telemetryService.appliedLimits.size)
    }

    @Test
    fun `emit failure is counted and reported and draining continues`() {
        logger.failOnSequence = 3
        val replay = createReplay()
        val changes = (3L..4L).map { change(it, "network", "value-$it") }
        changes.forEach { replay.onChange(journal, it, snapshot(it.seq, network(it.value)), null) }
        replay.onAppended(journal, changes.last())
        awaitWorker()

        assertEquals(listOf(4L), logger.sequenceNumbers())
        assertEquals(listOf(StateDropCount.CHANGE_EVENT.telemetryName to AppliedLimitType.DROP), telemetryService.appliedLimits)
        assertEquals(SdkErrorType.StateChangeEventFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `worker that refuses work loses events quietly`() {
        val replay = createReplay()
        executor.shutdownNow()
        val change = change(1, "network", "wifi")
        replay.onChange(journal, change, snapshot(1, network("wifi")), null)
        replay.onAppended(journal, change)

        assertTrue(logger.events.isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `concurrent reporters produce events in sequence order on the worker`() {
        val replay = createReplay()
        val recorderLock = Any()
        val appendQueue = LinkedBlockingQueue<StateJournalRecord>()
        var seq = 0L
        val reporters = Executors.newFixedThreadPool(REPORTER_THREADS)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val writing = writer.submit {
                repeat(REPORTER_THREADS * CHANGES_PER_THREAD) {
                    replay.onAppended(journal, appendQueue.take())
                }
            }
            val reporting = (1..REPORTER_THREADS).map { thread ->
                reporters.submit {
                    repeat(CHANGES_PER_THREAD) { index ->
                        synchronized(recorderLock) {
                            seq++
                            val change = change(seq, "state-$thread", "value-$index")
                            replay.onChange(journal, change, snapshot(seq, StateEntry("state-$thread", "value-$index", false)), null)
                            appendQueue.put(change)
                        }
                    }
                }
            }
            reporting.forEach { it.get(10, TimeUnit.SECONDS) }
            writing.get(10, TimeUnit.SECONDS)
            awaitWorker()
        } finally {
            reporters.shutdownNow()
            writer.shutdownNow()
        }

        assertEquals((1L..REPORTER_THREADS * CHANGES_PER_THREAD.toLong()).toList(), logger.sequenceNumbers())
        assertEquals(setOf(WORKER_THREAD), logger.events.map { it.threadName }.toSet())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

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
            executor.submit {}.get(10, TimeUnit.SECONDS)
        }
    }

    private fun network(value: String) = StateEntry("network", value, false)

    private fun snapshot(seq: Long, vararg entries: StateEntry) = StateSnapshot(seq, entries.toList(), seq)

    private fun opening(seq: Long, vararg entries: StateEntry) =
        StateJournalRecord.Opening(seq, PART_START_MS, entries.toList(), emptyMap())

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

    private class TestJournal : StateJournal {
        override fun handOver(record: StateJournalRecord): HandOverResult = HandOverResult.HANDED_OVER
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
    }
}
