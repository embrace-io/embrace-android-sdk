package io.embrace.android.embracesdk.benchmark

import java.io.FileOutputStream
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.journal.ChangeRecord
import io.embrace.android.embracesdk.internal.state.journal.JournalCodec
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.platform.app.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SessionPartStateToken
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.otel.state.StateOtel
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.ChangeLogBuilder
import io.embrace.android.embracesdk.internal.state.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Allocations of ordered state capture at 3 and 10 states, beside the span-per-state design where it has a counterpart.
 * Each benchmark reports its allocation count with the timings; only the allocation counts are meaningful on an emulator.
 */
@RunWith(Parameterized::class)
class StateCaptureBenchmarks(private val stateCount: Int) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private val clock = Clock { System.currentTimeMillis() }
    private val errorHandler: ErrorHandler = ErrorHandlerImpl(clock::now, { _, _, _ -> })
    private val counter = StateCounter { }
    private lateinit var recorder: StateRecorder
    private lateinit var declarations: List<StateDeclaration>
    private lateinit var dir: File

    // a worker that never runs while held, so the reporting thread's own cost is what is measured
    private val holdLatch = CountDownLatch(1)
    private val heldExecutor = Executors.newSingleThreadScheduledExecutor()
    private val heldWorker = BackgroundWorker(heldExecutor)
    private val freeWorker = BackgroundWorker(Executors.newSingleThreadScheduledExecutor())

    @Before
    fun setUp() {
        dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "state-bench").apply {
            deleteRecursively()
            mkdirs()
        }
        heldExecutor.submit { holdLatch.await() }
        recorder = StateRecorder(clock, counter, globalLimit = Int.MAX_VALUE)
        declarations = (0 until stateCount).map { StateDeclaration("state-$it", Int.MAX_VALUE, emptyList()) }
        declarations.forEach(recorder::onDeclaration)
        declarations.forEach { recorder.onUpdate(StateUpdate(it, StateValue.of("initial"), clock.now())) }
    }

    @After
    fun tearDown() {
        holdLatch.countDown()
        heldExecutor.shutdownNow()
        freeWorker.shutdownAndWait(1000)
    }

    private fun writer(worker: BackgroundWorker, name: String = "journal-${System.nanoTime()}") =
        JournalWriter({ File(dir, name) }, worker, counter, errorHandler)

    // each state alternates between two values on its own, so every call is a change
    private val flips = IntArray(MAX_STATES)

    private fun change(index: Int = 0) {
        val flip = ++flips[index]
        recorder.onUpdate(StateUpdate(declarations[index], StateValue.of(if (flip % 2 == 0) "wifi" else "none"), clock.now()))
    }

    private fun reportAfter(previous: Int) {
        recorder.beginJournal(writer(heldWorker), clock.now())
        repeat(previous) { change(it % stateCount) }
        benchmarkRule.measureRepeated { change() }
    }

    @Test
    fun reportChangeAfter50() = reportAfter(50)

    @Test
    fun reportChangeAfter500() = reportAfter(500)

    @Test
    fun reportChangeAfter1500() = reportAfter(1500)

    @Test
    fun reportChangeAfter5000() = reportAfter(5000)

    private fun persistAfter(previous: Int) {
        val file = File(dir, "persist-$previous")
        FileOutputStream(file, true).use { out ->
            out.write(JournalCodec.HEADER)
            repeat(previous) { out.write(JournalCodec.encode(ChangeRecord(it + 1L, 1000, "state-0", StateValue.of("wifi"), emptyList()))) }
            var seq = previous.toLong()
            benchmarkRule.measureRepeated {
                seq++
                out.write(JournalCodec.encode(ChangeRecord(seq, 1000, "state-0", StateValue.of("wifi"), emptyList())))
            }
        }
    }

    private fun persistAfterSpanPerStateDesign(previous: Int) {
        val sessionsDir = File(dir, "sessions-$previous").apply { mkdirs() }
        val directory = SessionPartDirectory(1000, "uuid", "user", "part")
        File(sessionsDir, directory.dirName).mkdirs()
        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { directory }
        val writer = SpanSnapshotsWriter(target, errorHandler)
        val events = (0 until previous).map {
            SpanEvent("transition", 1_000_000_000L + it, listOf(Attribute("emb.state.new_value", "wifi")))
        }
        val span = Span(
            traceId = "0123456789abcdef0123456789abcdef",
            spanId = "0123456789abcdef",
            parentSpanId = "0000000000000000",
            name = "emb-state-state-0",
            startTimeNanos = 1_000_000_000,
            status = Span.Status.UNSET,
            attributes = listOf(Attribute("emb.type", "state"), Attribute("emb.state.initial_value", "initial")),
            events = events,
        )
        benchmarkRule.measureRepeated {
            // the span-per-state design persists a change by writing the whole state span again
            writer.write(listOf(span))
        }
    }

    @Test
    fun persistChangeAfter50() = persistAfter(50)

    @Test
    fun persistChangeAfter500() = persistAfter(500)

    @Test
    fun persistChangeAfter1500() = persistAfter(1500)

    @Test
    fun persistChangeAfter5000() = persistAfter(5000)

    @Test
    fun persistChangeAfter50SpanPerStateDesign() = persistAfterSpanPerStateDesign(50)

    @Test
    fun persistChangeAfter500SpanPerStateDesign() = persistAfterSpanPerStateDesign(500)

    @Test
    fun persistChangeAfter1500SpanPerStateDesign() = persistAfterSpanPerStateDesign(1500)

    @Test
    fun persistChangeAfter5000SpanPerStateDesign() = persistAfterSpanPerStateDesign(5000)

    @Test
    fun reportChangeWithWorkerHeld() {
        recorder.beginJournal(writer(heldWorker), clock.now())
        benchmarkRule.measureRepeated { change() }
    }

    @Test
    fun reportChangeWithWorkerFree() {
        recorder.beginJournal(writer(freeWorker), clock.now())
        benchmarkRule.measureRepeated { change() }
    }

    @Test
    fun partChangeNoStateChanged() {
        recorder.beginJournal(writer(heldWorker), clock.now())
        benchmarkRule.measureRepeated {
            val next = runWithMeasurementDisabled { writer(heldWorker) }
            recorder.switchJournal(next, clock.now())
        }
    }

    @Test
    fun partChangeAfterEveryStateChangedFiveTimes() {
        recorder.beginJournal(writer(heldWorker), clock.now())
        benchmarkRule.measureRepeated {
            val next = runWithMeasurementDisabled {
                repeat(5) { declarations.indices.forEach { change(it) } }
                writer(heldWorker)
            }
            recorder.switchJournal(next, clock.now())
        }
    }

    @Test
    fun stampLogNoChangeSinceLast() {
        val harness = TelemetryDestinationHarness(
            useKotlinSdk = true,
            stateOtel = StateOtel(recorder, verbose = false, logReceivers = false, spanReceivers = false),
        )
        emitLog(harness)
        benchmarkRule.measureRepeated {
            emitLog(harness)
            runWithMeasurementDisabled { harness.logSink.flushBatch() }
        }
    }

    @Test
    fun stampLogFirstAfterChange() {
        val harness = TelemetryDestinationHarness(
            useKotlinSdk = true,
            stateOtel = StateOtel(recorder, verbose = false, logReceivers = false, spanReceivers = false),
        )
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled { change() }
            emitLog(harness)
            runWithMeasurementDisabled { harness.logSink.flushBatch() }
        }
    }

    @Test
    fun stampLogPerStateAttributesSpanPerStateDesign() {
        val metadata = (0 until stateCount).associate { "emb.state.state-$it" to "initial" }
        val harness = TelemetryDestinationHarness(useKotlinSdk = true, eventMetadataProvider = { metadata.toMap() })
        benchmarkRule.measureRepeated {
            emitLog(harness)
            runWithMeasurementDisabled { harness.logSink.flushBatch() }
        }
    }

    @Test
    fun stampLogNoState() {
        val harness = TelemetryDestinationHarness(useKotlinSdk = true)
        benchmarkRule.measureRepeated {
            emitLog(harness)
            runWithMeasurementDisabled { harness.logSink.flushBatch() }
        }
    }

    @Test
    fun reportChangeSpanPerStateDesign() {
        val harness = TelemetryDestinationHarness(useKotlinSdk = true)
        val tokens = (0 until stateCount).map { harness.destination.startSessionPartStateCapture(BenchState("state-$it")) }
        var i = 0
        benchmarkRule.measureRepeated {
            tokens[0].update("value-${i++ % 2}", clock.now())
        }
    }

    @Test
    fun partChangeSpanPerStateDesign() {
        val harness = TelemetryDestinationHarness(useKotlinSdk = true)
        var tokens: List<SessionPartStateToken<Any>> =
            (0 until stateCount).map { harness.destination.startSessionPartStateCapture(BenchState("state-$it")) }
        benchmarkRule.measureRepeated {
            tokens.forEach { it.end() }
            tokens = (0 until stateCount).map { harness.destination.startSessionPartStateCapture(BenchState("state-$it")) }
        }
    }

    @Test
    fun readPartBackForDelivery() {
        val file = File(dir, "read-back")
        val w = JournalWriter({ file }, freeWorker, counter, errorHandler)
        recorder.beginJournal(w, clock.now())
        repeat(READ_BACK_CHANGES) { change(it % stateCount) }
        recorder.endJournal()
        freeWorker.submit {}.get(10, TimeUnit.SECONDS)
        val reader = JournalReader(errorHandler)
        val sessionSpan = Span(
            traceId = "0123456789abcdef0123456789abcdef",
            spanId = "0123456789abcdef",
            startTimeNanos = 1,
            endTimeNanos = 2,
            attributes = listOf(Attribute("emb.session_part_id", "0123456789ABCDEF0123456789ABCDEF")),
        )
        benchmarkRule.measureRepeated {
            val journal = (reader.read(file) as JournalReadResult.Read).journal
            checkNotNull(ChangeLogBuilder.build(journal, sessionSpan))
        }
    }

    private fun emitLog(harness: TelemetryDestinationHarness) {
        harness.destination.addLog(
            schemaType = SchemaType.Log(TelemetryAttributes()),
            severity = LogSeverity.INFO,
            message = "a log",
        )
    }

    private class BenchState(name: String) : SchemaType.State<Any>("initial", name)

    companion object {
        private const val READ_BACK_CHANGES = 200
        private const val MAX_STATES = 16

        @JvmStatic
        @Parameterized.Parameters(name = "{0}_states")
        fun parameters(): List<Int> = listOf(3, 10)
    }
}
