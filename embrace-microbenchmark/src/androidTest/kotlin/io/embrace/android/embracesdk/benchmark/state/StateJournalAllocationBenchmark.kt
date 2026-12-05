package io.embrace.android.embracesdk.benchmark.state

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.embrace.android.embracesdk.benchmark.InMemorySessionPartSource
import io.embrace.android.embracesdk.benchmark.SimpleSessionFixture
import io.embrace.android.embracesdk.benchmark.TelemetryDestinationHarness
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SessionPartStateToken
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDecoder
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartFile
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.buildCompletedSpans
import io.embrace.android.embracesdk.internal.session.persistence.buildSessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.buildSpanSnapshots
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilderImpl
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReader
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Counts what recording state costs in objects allocated, with state changes journaled and, beside it, with a span
 * for each state as the SDK recorded state before. Every count is of the measuring thread's own allocations, and no
 * time is measured: the figures are for a release build and mean the same on an emulator as on a device.
 *
 * Each figure is written to the log under [TAG], as `name states=<count> objects=<per operation>`.
 */
@RunWith(Parameterized::class)
internal class StateJournalAllocationBenchmark(private val stateCount: Int) {

    private val allocations = ThreadAllocations()
    private val telemetry = NoTelemetry()
    private val errorHandler = FailingErrorHandler()
    private val executors = mutableListOf<ScheduledExecutorService>()
    private lateinit var sessionsDir: File

    @Before
    fun setUp() {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        sessionsDir = File(cacheDir, "state-benchmark-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        executors.forEach { it.shutdownNow() }
        sessionsDir.deleteRecursively()
    }

    /**
     * The counter itself: one allocation is counted as one.
     */
    @Test
    fun counterCountsThisThreadsAllocations() {
        val kept = arrayOfNulls<Any>(MEASURED)
        val perOperation = allocations.perOperation(MEASURED) { kept[it] = Any() }
        report("counter.one_object", perOperation)
        assertTrue("$perOperation", perOperation >= 1.0 && perOperation < 2.0)
    }

    @Test
    fun reportAChangeAfterManyChanges() {
        val journaled = journaledHarness(newWorker())
        var made = 0
        CHECKPOINTS.forEach { checkpoint ->
            while (made < checkpoint) {
                journaled.change(made, TEXTS[made++ % TEXTS.size])
            }
            val start = made
            report("journal.report.after_$checkpoint", allocations.perOperation(MEASURED) { journaled.change(start + it, TEXTS[(start + it) % TEXTS.size]) })
            made += MEASURED
        }

        val spans = SpanPerState(stateCount)
        made = 0
        CHECKPOINTS.forEach { checkpoint ->
            while (made < checkpoint) {
                spans.change(made, TEXTS[made++ % TEXTS.size])
            }
            val start = made
            report("spans.report.after_$checkpoint", allocations.perOperation(MEASURED) { spans.change(start + it, TEXTS[(start + it) % TEXTS.size]) })
            made += MEASURED
        }
    }

    @Test
    fun persistAChangeAfterManyChanges() {
        // the journal's worker is the thread that persists, so the count is read on that thread
        val worker = newWorker()
        val journaled = journaledHarness(worker)
        var made = 0
        CHECKPOINTS.forEach { checkpoint ->
            while (made < checkpoint) {
                journaled.change(made, TEXTS[made++ % TEXTS.size])
            }
            val before = worker.submit<Int> { allocations.count() }.get()
            repeat(MEASURED) { journaled.change(made, TEXTS[made++ % TEXTS.size]) }
            val after = worker.submit<Int> { allocations.count() }.get()
            report("journal.persist.after_$checkpoint", (after - before).toDouble() / MEASURED)
        }

        // a state's span is written whole each time it is persisted, with every change it holds
        val spans = SpanPerState(stateCount)
        made = 0
        CHECKPOINTS.forEach { checkpoint ->
            while (made < checkpoint) {
                spans.change(made, TEXTS[made++ % TEXTS.size])
            }
            val running = spans.runningSpans()
            report("spans.persist.after_$checkpoint", allocations.perOperation(PERSISTS) { SpanCollection.ADAPTER.encode(buildSpanSnapshots(running)) })
        }
    }

    @Test
    fun changePart() {
        // the worker is held, so that only the part-changing thread is at work
        val journaled = journaledHarness(heldWorker())
        val unchanged = List(PART_CHANGES) { journaled.prepareJournal() }
        report("journal.part_change.no_change", allocations.perOperation(PART_CHANGES) { journaled.changePart(unchanged[it]) })

        var objects = 0
        var made = 0
        repeat(PART_CHANGES) {
            repeat(CHANGES_OF_EACH_STATE * stateCount) { journaled.change(made, TEXTS[made++ % TEXTS.size]) }
            val next = journaled.prepareJournal()
            val before = allocations.count()
            journaled.changePart(next)
            objects += allocations.count() - before
        }
        report("journal.part_change.after_five_changes_of_each", objects.toDouble() / PART_CHANGES)

        val spans = SpanPerState(stateCount)
        report("spans.part_change.no_change", allocations.perOperation(PART_CHANGES) { spans.changePart() })
        objects = 0
        made = 0
        repeat(PART_CHANGES) {
            repeat(CHANGES_OF_EACH_STATE * stateCount) { spans.change(made, TEXTS[made++ % TEXTS.size]) }
            val before = allocations.count()
            spans.changePart()
            objects += allocations.count() - before
        }
        report("spans.part_change.after_five_changes_of_each", objects.toDouble() / PART_CHANGES)
    }

    @Test
    fun reportAChangeWithTheWorkerHeldAndIdle() {
        val held = journaledHarness(heldWorker())
        repeat(WARM_UP) { held.change(it, TEXTS[it]) }
        report("journal.report.worker_held", allocations.perOperation(MEASURED) { held.change(it, TEXTS[WARM_UP + it]) })

        // each change waits for the worker to catch up first, outside the count, so that it finds the worker idle and
        // has to wake it: a tight loop would keep the worker busy and measure the held path a second time
        val idleWorker = newWorker()
        val idle = journaledHarness(idleWorker)
        repeat(WARM_UP) { idle.change(it, TEXTS[it]) }
        var objects = 0
        repeat(MEASURED) {
            idleWorker.submit {}.get()
            val before = allocations.count()
            idle.change(it, TEXTS[WARM_UP + it])
            objects += allocations.count() - before
        }
        report("journal.report.worker_idle", objects.toDouble() / MEASURED)
    }

    @Test
    fun stampALog() {
        val journaled = journaledHarness(newWorker())
        val withJournal = TelemetryDestinationHarness(useKotlinSdk = true, stateSnapshots = journaled.recorder)
        val log = SchemaType.Log(TelemetryAttributes())
        repeat(WARM_UP) { withJournal.destination.addLog(log, LogSeverity.INFO, "message") }
        withJournal.logSink.flushBatch()
        report("journal.log.no_change_since_last", allocations.perOperation(MEASURED) { withJournal.destination.addLog(log, LogSeverity.INFO, "message") })
        withJournal.logSink.flushBatch()

        var objects = 0
        repeat(MEASURED) {
            journaled.change(it, TEXTS[it])
            val before = allocations.count()
            withJournal.destination.addLog(log, LogSeverity.INFO, "message")
            objects += allocations.count() - before
        }
        report("journal.log.first_after_a_change", objects.toDouble() / MEASURED)

        // before the journal, a log was given an attribute for each state from what each state's span held
        val states = (0 until stateCount).associate { "emb.state.state-$it" to "initial" }
        val withSpans = TelemetryDestinationHarness(useKotlinSdk = true, eventMetadataProvider = { HashMap(states) })
        repeat(WARM_UP) { withSpans.destination.addLog(log, LogSeverity.INFO, "message") }
        withSpans.logSink.flushBatch()
        report("spans.log", allocations.perOperation(MEASURED) { withSpans.destination.addLog(log, LogSeverity.INFO, "message") })

        val withNoState = TelemetryDestinationHarness(useKotlinSdk = true)
        repeat(WARM_UP) { withNoState.destination.addLog(log, LogSeverity.INFO, "message") }
        withNoState.logSink.flushBatch()
        report("no_state.log", allocations.perOperation(MEASURED) { withNoState.destination.addLog(log, LogSeverity.INFO, "message") })
    }

    @Test
    fun readAPartBack() {
        val fixture = SimpleSessionFixture()
        val metadata = SessionMetadata.ADAPTER.encode(
            buildSessionMetadata(
                metadata = fixture.metadata,
                resource = fixture.resource,
                directory = fixture.directory,
                envelopeVersion = fixture.envelopeVersion,
                envelopeType = fixture.envelopeType,
                sharedLibSymbolMapping = null,
            ),
        )

        val sessionSpan = Span(
            traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = "aaaaaaaaaaaaaaa1",
            name = "emb-session",
            startTimeNanos = StateJournalHarness.START_MS * 1_000_000,
            endTimeNanos = (StateJournalHarness.START_MS + 60_000) * 1_000_000,
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.session_part_id", "8CB4C22C53FEAE50D94E97B2A94E6B1E"),
            ),
        )

        // the same changes, kept as a journal and as an event on each state's span
        val journaled = journaledHarness(newWorker().also { worker -> worker.submit {}.get() })
        val spans = SpanPerState(stateCount)
        repeat(CHANGES_READ_BACK * stateCount) {
            journaled.change(it, TEXTS[it % TEXTS.size])
            spans.change(it, TEXTS[it % TEXTS.size])
        }
        journaled.endPart()
        executors.forEach { it.submit {}.get(10, TimeUnit.SECONDS) }
        val journal = File(journaled.lastPartDir(), "state_journal.pb").readBytes()
        val withJournal = mapOf(
            SessionPartFile.METADATA to metadata,
            SessionPartFile.COMPLETED_SPANS to SpanCollection.ADAPTER.encode(buildCompletedSpans(listOf(sessionSpan))),
            SessionPartFile.STATE_JOURNAL to journal,
        )
        val withSpans = mapOf(
            SessionPartFile.METADATA to metadata,
            SessionPartFile.COMPLETED_SPANS to SpanCollection.ADAPTER.encode(buildCompletedSpans(spans.endedSpans() + sessionSpan)),
        )
        val decoder = SessionPartDecoder(errorHandler)
        val reader = StateJournalReader(errorHandler)
        val builder = StateChangeLogBuilderImpl()

        val readJournaled = {
            val part = checkNotNull(decoder.decode(InMemorySessionPartSource(withJournal)))
            val contents = (reader.read(InMemorySessionPartSource(withJournal)) as StateJournalReadResult.Read).contents
            checkNotNull(builder.build(contents, part.envelope.data.spans.orEmpty().single()))
            part
        }
        val readSpans = { checkNotNull(decoder.decode(InMemorySessionPartSource(withSpans))) }
        repeat(WARM_UP_READS) {
            readJournaled()
            readSpans()
        }
        report("journal.read_part_back", allocations.perOperation(READS) { readJournaled() })
        report("spans.read_part_back", allocations.perOperation(READS) { readSpans() })
    }

    private fun journaledHarness(worker: ScheduledExecutorService): StateJournalHarness =
        StateJournalHarness(stateCount, sessionsDir, worker, telemetry, errorHandler).apply {
            declareStates()
            changePart(prepareJournal())
        }

    private fun newWorker(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor().also { executors.add(it) }

    /**
     * A worker that takes what it is handed and runs none of it.
     */
    private fun heldWorker(): ScheduledExecutorService = newWorker().also { worker ->
        val started = CountDownLatch(1)
        worker.submit {
            started.countDown()
            CountDownLatch(1).await()
        }
        started.await()
    }

    private fun report(name: String, objects: Double) {
        Log.i(TAG, "$name states=$stateCount objects=${"%.2f".format(objects)}")
    }

    /**
     * State as the SDK recorded it before changes were journaled: one span per state, with one event per
     * change, ended and started again at each change of part.
     */
    private class SpanPerState(private val stateCount: Int) {
        private val harness = TelemetryDestinationHarness(useKotlinSdk = true)
        private var timeMs = StateJournalHarness.START_MS
        private var tokens: List<SessionPartStateToken<String>> = start()

        fun change(index: Int, text: String) {
            tokens[index % stateCount].update(text, ++timeMs)
        }

        fun changePart() {
            tokens.forEach { it.end() }
            tokens = start()
        }

        fun runningSpans(): List<Span> = harness.spanRepository.getActiveEmbraceSpans().mapNotNull { it.snapshot() }

        fun endedSpans(): List<Span> {
            tokens.forEach { it.end() }
            return harness.spanRepository.flushOtelSpans()
        }

        private fun start(): List<SessionPartStateToken<String>> = List(stateCount) { index ->
            harness.destination.startSessionPartStateCapture(BenchmarkState("initial", "state-$index"))
        }
    }

    internal companion object {
        const val TAG = "StateJournalBenchmark"
        const val MEASURED = 200
        const val WARM_UP = 200
        const val PERSISTS = 20
        const val PART_CHANGES = 50
        const val CHANGES_OF_EACH_STATE = 5
        const val CHANGES_READ_BACK = 100
        const val READS = 20
        const val WARM_UP_READS = 5
        val CHECKPOINTS = listOf(50, 500, 1_500, 5_000)

        // made ahead, so that no measured operation allocates its own value
        val TEXTS = Array(8_192) { "value-$it" }

        @JvmStatic
        @Parameterized.Parameters(name = "{0} states")
        fun stateCounts(): List<Array<Any>> = listOf(arrayOf(3), arrayOf(10))
    }
}
