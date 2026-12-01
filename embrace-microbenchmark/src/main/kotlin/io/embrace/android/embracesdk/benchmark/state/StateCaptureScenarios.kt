package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.benchmark.TelemetryDestinationHarness
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SessionPartStateToken
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.FileStateJournalStorage
import io.embrace.android.embracesdk.internal.session.persistence.QueuedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.ReadStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.session.persistence.readStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.toChangeLogSpan
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournal
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * What a block allocated on the thread that ran it. A field is negative where the platform cannot say.
 */
class Allocations(val count: Long, val bytes: Long)

/**
 * Measures what a block allocates on the calling thread.
 */
fun interface AllocationMeter {
    fun measure(block: () -> Unit): Allocations
}

/**
 * One figure: what one operation of [scenario] allocated on the thread that ran it, with [states] states, and where the
 * operation leaves bytes behind, how many.
 */
class StateMeasurement(
    val scenario: String,
    val variant: String,
    val states: Int,
    val detail: String,
    val allocationsPerOp: Double,
    val allocatedBytesPerOp: Double,
    val bytesWritten: Long = -1,
) {
    fun toRow(): String = listOf(
        scenario,
        variant,
        states,
        detail,
        if (allocationsPerOp < 0) NOT_KNOWN else "%.2f".format(allocationsPerOp),
        if (allocatedBytesPerOp < 0) NOT_KNOWN else "%.1f".format(allocatedBytesPerOp),
        if (bytesWritten < 0) NOT_KNOWN else bytesWritten,
    ).joinToString("\t")

    companion object {
        const val HEADER = "scenario\tvariant\tstates\tdetail\tallocations_per_op\tallocated_bytes_per_op\tbytes_written"
        private const val NOT_KNOWN = "n/a"
    }
}

/**
 * The operations state capture adds to the SDK, each run with the ordered recorder ("recorder") and beside it with a span for
 * each state ("span-per-state") where that has a counterpart. Nothing here measures time: only allocations and bytes, which
 * do not depend on how fast the device is.
 */
class StateCaptureScenarios(
    private val meter: AllocationMeter,
    private val workDir: File,
    private val onResult: (StateMeasurement) -> Unit = {},
) {

    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val errorHandler = ErrorHandlerImpl(clock::now, ::androidLogcat)

    fun runAll(): List<StateMeasurement> = STATE_COUNTS.flatMap { states ->
        val groups = listOf(
            ::reportAfterManyChanges,
            ::persistAfterManyChanges,
            ::partChanges,
            ::reportWithWorker,
            ::logs,
            ::readBack,
        )
        groups.flatMap { group -> group(states).onEach(onResult) }
    }

    private fun reportAfterManyChanges(states: Int): List<StateMeasurement> = PRIOR_CHANGES.flatMap { prior ->
        val recorder = RecorderFixture(states)
        val spans = SpanPerStateFixture(states)
        listOf(
            measurement("report-change", RECORDER, states, "after $prior changes") {
                perOp(
                    prepare = {
                        recorder.beginJournal(heldJournal())
                        repeat(prior) { recorder.change(it) }
                    },
                    op = { recorder.change(it) },
                )
            },
            measurement("report-change", SPAN_PER_STATE, states, "after $prior changes") {
                perOp(
                    prepare = {
                        spans.restart()
                        repeat(prior) { spans.change(it) }
                    },
                    op = { spans.change(it) },
                )
            },
        )
    }

    private fun persistAfterManyChanges(states: Int): List<StateMeasurement> = PRIOR_CHANGES.flatMap { prior ->
        val recorder = RecorderFixture(states)
        val file = File(workDir, "persist-$states-$prior.pb")
        var writer: StateJournalWriter? = null
        var sequence = 0L
        val recorded = perOp(
            prepare = {
                file.delete()
                val fresh = StateJournalWriter(FileStateJournalStorage(file))
                fresh.append(StateJournalRecord.Open(now, recorder.recorder.current(), emptyList()))
                sequence = recorder.recorder.current().sequence
                repeat(prior) { fresh.append(changeRecord(++sequence, states)) }
                writer = fresh
            },
            op = { checkNotNull(writer).append(changeRecord(++sequence, states)) },
        )
        val sizeBefore = file.length()
        checkNotNull(writer).append(changeRecord(++sequence, states))
        val recordBytes = file.length() - sizeBefore

        val spans = SpanPerStateFixture(states)
        val snapshotsDir = File(workDir, "snapshots-$states-$prior").apply {
            deleteRecursively()
            mkdirs()
        }
        val snapshots = spans.snapshotWriter(snapshotsDir)
        val perSpan = perOp(
            prepare = {
                spans.restart()
                repeat(prior) { spans.change(it) }
            },
            between = { spans.change(it) },
            op = { snapshots.append(listOf(spans.snapshotOf(it))) { emptyList() } },
        )
        val snapshotBefore = spans.snapshotFileLength()
        snapshots.append(listOf(spans.snapshotOf(0))) { emptyList() }
        val snapshotBytes = spans.snapshotFileLength() - snapshotBefore
        listOf(
            StateMeasurement("persist-change", RECORDER, states, "after $prior changes", recorded.count, recorded.bytes, recordBytes),
            StateMeasurement("persist-change", SPAN_PER_STATE, states, "after $prior changes", perSpan.count, perSpan.bytes, snapshotBytes),
        )
    }

    private fun partChanges(states: Int): List<StateMeasurement> = listOf(0, 5).flatMap { changesEach ->
        val detail = if (changesEach == 0) "no state changed" else "every state changed $changesEach times"
        val recorder = RecorderFixture(states)
        val spans = SpanPerStateFixture(states)
        recorder.beginJournal(heldJournal())
        spans.restart()
        var next: StateJournal = heldJournal()

        // what a part's journal opens with is the one thing a part change writes for state: a value for each state
        val openingFile = File(workDir, "opening-$states.pb").apply { delete() }
        StateJournalWriter(FileStateJournalStorage(openingFile))
            .append(StateJournalRecord.Open(now, recorder.recorder.current(), emptyList()))
        listOf(
            measurement("part-change", RECORDER, states, detail, openingFile.length()) {
                perOp(
                    ops = PART_OPS,
                    between = {
                        repeat(states * changesEach) { recorder.change(it) }
                        next = heldJournal()
                    },
                    op = { recorder.beginJournal(next) },
                )
            },
            measurement("part-change", SPAN_PER_STATE, states, detail) {
                perOp(
                    ops = PART_OPS,
                    between = { repeat(states * changesEach) { spans.change(it) } },
                    op = { spans.restart() },
                )
            },
        )
    }

    private fun reportWithWorker(states: Int): List<StateMeasurement> {
        val recorder = RecorderFixture(states)
        val executor = Executors.newSingleThreadScheduledExecutor()
        val file = File(workDir, "free-$states.pb")
        try {
            return listOf(
                measurement("report-change-worker-held", RECORDER, states, "worker never runs") {
                    perOp(prepare = { recorder.beginJournal(heldJournal()) }, op = { recorder.change(it) })
                },
                measurement("report-change-worker-free", RECORDER, states, "worker idle between reports") {
                    perOp(
                        prepare = {
                            file.delete()
                            val journal = QueuedStateJournal(
                                BackgroundWorker(executor),
                                { StateJournalWriter(FileStateJournalStorage(file)) },
                            )
                            recorder.beginJournal(journal)
                        },
                        // the worker finishes each write before the next report, so every report has to wake it
                        between = { executor.submit {}.get(10, TimeUnit.SECONDS) },
                        op = { recorder.change(it) },
                    )
                },
            )
        } finally {
            executor.shutdown()
            executor.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    private fun logs(states: Int): List<StateMeasurement> {
        val recorder = RecorderFixture(states)
        val stamped = TelemetryDestinationHarness(useKotlinSdk = true, clock = clock, stateRecorder = recorder.recorder)
        val names = (0 until states).map { "emb.state.state-$it" }
        val perState = TelemetryDestinationHarness(
            useKotlinSdk = true,
            clock = clock,
            // one attribute for each state, put together again for every log
            eventMetadataProvider = { buildMap { names.forEachIndexed { i, name -> put(name, VALUES[i % VALUES.size]) } } },
        )
        val plain = TelemetryDestinationHarness(useKotlinSdk = true, clock = clock)
        fun TelemetryDestinationHarness.log() {
            destination.addLog(SchemaType.Log(LOG_ATTRIBUTES), LogSeverity.INFO, "message")
        }
        fun TelemetryDestinationHarness.drain() {
            logSink.flushBatch()
        }
        return listOf(
            measurement("log-no-change-since-last", RECORDER, states, "packed stamp") {
                perOp(prepare = { stamped.drain() }, op = { stamped.log() })
            },
            measurement("log-no-change-since-last", SPAN_PER_STATE, states, "attribute for each state") {
                perOp(prepare = { perState.drain() }, op = { perState.log() })
            },
            measurement("log-no-change-since-last", NO_STATE, states, "no state on the log") {
                perOp(prepare = { plain.drain() }, op = { plain.log() })
            },
            measurement("log-first-after-change", RECORDER, states, "packed stamp put together") {
                perOp(prepare = { stamped.drain() }, between = { recorder.change(it) }, op = { stamped.log() })
            },
            measurement("log-first-after-change", SPAN_PER_STATE, states, "attribute for each state") {
                perOp(prepare = { perState.drain() }, op = { perState.log() })
            },
        )
    }

    private fun readBack(states: Int): List<StateMeasurement> {
        val partDir = File(workDir, "read-$states").apply {
            deleteRecursively()
            mkdirs()
        }
        val recorder = RecorderFixture(states)
        val writer = StateJournalWriter(FileStateJournalStorage(File(partDir, "state_journal.pb")))
        writer.append(StateJournalRecord.Open(now, recorder.recorder.current(), emptyList()))
        var sequence = recorder.recorder.current().sequence
        repeat(READ_BACK_CHANGES) { writer.append(changeRecord(++sequence, states)) }
        writer.append(StateJournalRecord.Close(sequence, 0, null, emptyList()))
        val sessionSpan = Span(
            startTimeNanos = 1,
            endTimeNanos = 2,
            attributes = listOf(Attribute("emb.session_part_id", "A".repeat(32))),
        )

        val spansDir = SessionPartDirectory(now, "uuid", "user", "part")
        val sessionsDir = File(workDir, "read-spans-$states").apply {
            deleteRecursively()
            File(this, spansDir.dirName).mkdirs()
        }
        val perStateSpans = (0 until states).map { state ->
            Span(
                traceId = "0".repeat(32),
                spanId = "%016x".format(state + 1),
                name = "emb-state-state-$state",
                startTimeNanos = 1,
                endTimeNanos = 2,
                attributes = listOf(Attribute("emb.type", "state"), Attribute("emb.state.initial_value", VALUES[0])),
                events = (0 until READ_BACK_CHANGES / states).map {
                    SpanEvent("transition", it.toLong(), listOf(Attribute("emb.state.new_value", VALUES[it % VALUES.size])))
                },
            )
        }
        CompletedSpansWriter(SessionPartWriteTarget(lazy { sessionsDir }, clock) { spansDir }, errorHandler).write(perStateSpans)
        val spansFile = File(File(sessionsDir, spansDir.dirName), "completed_spans.pb")

        return listOf(
            measurement("read-part-back", RECORDER, states, "$READ_BACK_CHANGES changes", File(partDir, "state_journal.pb").length()) {
                perOp(ops = READ_OPS) {
                    val journal = readStateJournal(partDir) as ReadStateJournal.Contents
                    checkNotNull(journal.toChangeLogSpan(sessionSpan))
                }
            },
            measurement("read-part-back", SPAN_PER_STATE, states, "$READ_BACK_CHANGES changes", spansFile.length()) {
                perOp(ops = READ_OPS) { SpanCollection.ADAPTER.decode(spansFile.readBytes()) }
            },
        )
    }

    private fun measurement(
        scenario: String,
        variant: String,
        states: Int,
        detail: String,
        bytesWritten: Long = -1,
        run: () -> PerOp,
    ): StateMeasurement {
        val perOp = run()
        return StateMeasurement(scenario, variant, states, detail, perOp.count, perOp.bytes, bytesWritten)
    }

    /**
     * Runs [op] [ops] times after [prepare] and returns what one run allocated, taking the least of several rounds so that
     * one-off allocations, such as a collection growing, are not charged to the operation. Work in [between] is not counted.
     */
    private fun perOp(
        ops: Int = OPS,
        prepare: () -> Unit = {},
        between: ((Int) -> Unit)? = null,
        op: (Int) -> Unit,
    ): PerOp {
        var leastCount = Double.MAX_VALUE
        var leastBytes = Double.MAX_VALUE
        repeat(ROUNDS) {
            prepare()
            var count = 0L
            var bytes = 0L
            if (between == null) {
                val all = meter.measure { for (i in 0 until ops) op(i) }
                count = all.count
                bytes = all.bytes
            } else {
                for (i in 0 until ops) {
                    between(i)
                    val one = meter.measure { op(i) }
                    count += one.count
                    bytes += one.bytes
                }
            }
            leastCount = minOf(leastCount, count.toDouble() / ops)
            leastBytes = minOf(leastBytes, bytes.toDouble() / ops)
        }
        return PerOp(leastCount, leastBytes)
    }

    private class PerOp(val count: Double, val bytes: Double)

    private fun changeRecord(sequence: Long, states: Int) = StateJournalRecord.Change(
        sequence = sequence,
        timestampMs = now,
        name = "state-${sequence % states}",
        value = StateValue.of(VALUES[(sequence % VALUES.size).toInt()]),
        attributes = emptyList(),
    )

    /**
     * A journal whose worker never runs, so that offering to it costs what a report pays and nothing is ever written.
     */
    private fun heldJournal(): StateJournal = QueuedStateJournal(BackgroundWorker(HeldExecutor), { null })

    private object HeldExecutor : ScheduledThreadPoolExecutor(1) {
        override fun submit(task: Runnable): Future<*> = FutureTask(task, Unit)
    }

    private inner class RecorderFixture(private val states: Int) {
        val recorder = StateRecorder(clock, NoTelemetry, globalChangeLimit = Int.MAX_VALUE)
        private val declarations = (0 until states).map { StateDeclaration("state-$it", Int.MAX_VALUE) }
        private var changes = 0

        init {
            declarations.forEach(recorder::onDeclaration)
            declarations.forEach { recorder.onUpdate(StateUpdate(it, StateValue.of("initial"), now)) }
        }

        fun beginJournal(journal: StateJournal) = recorder.beginJournal(journal, now)

        fun change(index: Int) {
            val value = VALUES[changes++ % VALUES.size]
            recorder.onUpdate(StateUpdate(declarations[index % states], StateValue.of(value), now))
        }
    }

    /**
     * The design the recorder replaces: a live span for each state, with an event added to it for each change.
     */
    private inner class SpanPerStateFixture(private val states: Int) {
        private val harness = TelemetryDestinationHarness(useKotlinSdk = true, clock = clock)
        private var tokens: List<SessionPartStateToken<String>> = emptyList()
        private var spans: List<EmbraceSdkSpan> = emptyList()
        private var changes = 0
        private var snapshotFile: File? = null

        fun restart() {
            tokens.forEach { it.end() }
            val started = ArrayList<EmbraceSdkSpan>(states)
            tokens = (0 until states).map { state ->
                val before = harness.spanRepository.getActiveEmbraceSpans().toSet()
                val token = harness.destination.startSessionPartStateCapture(BenchState("initial", "state-$state"))
                started.add(harness.spanRepository.getActiveEmbraceSpans().first { it !in before })
                token
            }
            spans = started
        }

        fun change(index: Int) {
            tokens[index % states].update(VALUES[changes++ % VALUES.size], now)
        }

        fun snapshotOf(index: Int): Span = checkNotNull(spans[index % states].snapshot())

        fun snapshotWriter(dir: File): SpanSnapshotsWriter {
            val directory = SessionPartDirectory(now, "uuid", "user", "part")
            val partDir = File(dir, directory.dirName).apply { mkdirs() }
            snapshotFile = File(partDir, "span_snapshots.pb")
            return SpanSnapshotsWriter(SessionPartWriteTarget(lazy { dir }, clock) { directory }, errorHandler)
        }

        fun snapshotFileLength(): Long = snapshotFile?.length() ?: 0L
    }

    private class BenchState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)

    private object NoTelemetry : InternalTelemetryService {
        override fun onPublicApiCalled(name: String) = Unit
        override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit
        override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) = Unit
        override fun trackSlowCallback(name: String, durationMs: Long) = Unit
        override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
    }

    companion object {
        const val RECORDER = "recorder"
        const val SPAN_PER_STATE = "span-per-state"
        const val NO_STATE = "no-state"

        val STATE_COUNTS = listOf(3, 10)
        val PRIOR_CHANGES = listOf(50, 500, 1_500, 5_000)

        private const val OPS = 200
        private const val PART_OPS = 20
        private const val READ_OPS = 5
        private const val ROUNDS = 5
        private const val READ_BACK_CHANGES = 1_200
        private val VALUES = Array(64) { "value-$it" }
        private val LOG_ATTRIBUTES = TelemetryAttributes()

        /**
         * The packed stamp for [states] states, to size it without a device.
         */
        fun packedStamp(states: Int): String = StateSnapshot.of(
            sequence = 1,
            names = (0 until states).map { "state-$it" },
            values = (0 until states).map { StateValue.of(VALUES[it]) },
        ).packed()
    }
}
