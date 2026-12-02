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
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.journal.FileStateJournalStorage
import io.embrace.android.embracesdk.internal.session.persistence.journal.QueuedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalContents
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import io.embrace.android.embracesdk.internal.session.persistence.journal.toChangeLogSpan
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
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
    private val heldExecutor = HeldExecutor()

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
                perOperation(
                    prepare = {
                        recorder.beginJournal(heldJournal())
                        repeat(prior) { recorder.update(it) }
                    },
                    op = { recorder.update(it) },
                )
            },
            measurement("report-change", SPAN_PER_STATE, states, "after $prior changes") {
                perOperation(
                    prepare = {
                        spans.restart()
                        repeat(prior) { spans.update(it) }
                    },
                    op = { spans.update(it) },
                )
            },
        )
    }

    private fun persistAfterManyChanges(states: Int): List<StateMeasurement> = PRIOR_CHANGES.flatMap { prior ->
        val recorder = RecorderFixture(states)
        val file = File(workDir, "persist-$states-$prior.pb")
        var writer: StateJournalWriter? = null
        var sequence = 0L
        val recorded = perOperation(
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
        val perSpan = perOperation(
            prepare = {
                spans.restart()
                repeat(prior) { spans.update(it) }
            },
            between = { spans.update(it) },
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

        // the journal's opening record is all a part change writes for state
        val openingFile = File(workDir, "opening-$states.pb").apply { delete() }
        StateJournalWriter(FileStateJournalStorage(openingFile))
            .append(StateJournalRecord.Open(now, recorder.recorder.current(), emptyList()))
        listOf(
            measurement("part-change", RECORDER, states, detail, openingFile.length()) {
                perOperation(
                    operationCount = PART_CHANGE_OPERATION_COUNT,
                    between = {
                        repeat(states * changesEach) { recorder.update(it) }
                        next = heldJournal()
                    },
                    op = { recorder.beginJournal(next) },
                )
            },
            measurement("part-change", SPAN_PER_STATE, states, detail) {
                perOperation(
                    operationCount = PART_CHANGE_OPERATION_COUNT,
                    between = { repeat(states * changesEach) { spans.update(it) } },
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
                    perOperation(prepare = { recorder.beginJournal(heldJournal()) }, op = { recorder.update(it) })
                },
                measurement("report-change-worker-free", RECORDER, states, "worker idle between reports") {
                    perOperation(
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
                        op = { recorder.update(it) },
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
            eventMetadataProvider = { buildMap { names.forEachIndexed { index, name -> put(name, VALUES[index % VALUES.size]) } } },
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
                perOperation(prepare = { stamped.drain() }, op = { stamped.log() })
            },
            measurement("log-no-change-since-last", SPAN_PER_STATE, states, "attribute for each state") {
                perOperation(prepare = { perState.drain() }, op = { perState.log() })
            },
            measurement("log-no-change-since-last", NO_STATE, states, "no state on the log") {
                perOperation(prepare = { plain.drain() }, op = { plain.log() })
            },
            measurement("log-first-after-change", RECORDER, states, "packed stamp put together") {
                perOperation(prepare = { stamped.drain() }, between = { recorder.update(it) }, op = { stamped.log() })
            },
            measurement("log-first-after-change", SPAN_PER_STATE, states, "attribute for each state") {
                perOperation(prepare = { perState.drain() }, op = { perState.log() })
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

        val reader = StateJournalReader()
        return listOf(
            measurement("read-part-back", RECORDER, states, "$READ_BACK_CHANGES changes", File(partDir, "state_journal.pb").length()) {
                perOperation(operationCount = READ_BACK_OPERATION_COUNT) {
                    val journal = reader.read(partDir) as StateJournalContents
                    checkNotNull(journal.toChangeLogSpan(sessionSpan))
                }
            },
            measurement("read-part-back", SPAN_PER_STATE, states, "$READ_BACK_CHANGES changes", spansFile.length()) {
                perOperation(operationCount = READ_BACK_OPERATION_COUNT) { SpanCollection.ADAPTER.decode(spansFile.readBytes()) }
            },
        )
    }

    private fun measurement(
        scenario: String,
        variant: String,
        states: Int,
        detail: String,
        bytesWritten: Long = -1,
        run: () -> PerOperation,
    ): StateMeasurement {
        val perOperation = run()
        return StateMeasurement(scenario, variant, states, detail, perOperation.count, perOperation.bytes, bytesWritten)
    }

    /**
     * Runs [op] [operationCount] times after [prepare] and returns what one run allocated, taking the least of several rounds so that
     * one-off allocations, such as a collection growing, are not charged to the operation. Work in [between] is not counted.
     */
    private fun perOperation(
        operationCount: Int = OPERATION_COUNT,
        prepare: () -> Unit = {},
        between: ((Int) -> Unit)? = null,
        op: (Int) -> Unit,
    ): PerOperation {
        var leastCount = Double.MAX_VALUE
        var leastBytes = Double.MAX_VALUE
        repeat(ROUNDS) {
            prepare()
            var count = 0L
            var bytes = 0L
            if (between == null) {
                val all = meter.measure { for (index in 0 until operationCount) op(index) }
                count = all.count
                bytes = all.bytes
            } else {
                for (index in 0 until operationCount) {
                    between(index)
                    val one = meter.measure { op(index) }
                    count += one.count
                    bytes += one.bytes
                }
            }
            leastCount = minOf(leastCount, count.toDouble() / operationCount)
            leastBytes = minOf(leastBytes, bytes.toDouble() / operationCount)
        }
        return PerOperation(leastCount, leastBytes)
    }

    private class PerOperation(val count: Double, val bytes: Double)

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
    private fun heldJournal(): StateJournal = QueuedStateJournal(BackgroundWorker(heldExecutor), { null })

    private class HeldExecutor : ScheduledThreadPoolExecutor(1) {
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

        fun update(index: Int) {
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

        fun update(index: Int) {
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

        private const val OPERATION_COUNT = 200
        private const val PART_CHANGE_OPERATION_COUNT = 20
        private const val READ_BACK_OPERATION_COUNT = 5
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
