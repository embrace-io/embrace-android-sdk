package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * The measurements of what capturing states costs, each made the same way for both ways of capturing them, so that the
 * figures of one can be set beside the other's. Nothing here measures time.
 *
 * A figure is what the thread that did the operation allocated for it, read from [meter], and where the operation
 * writes to the device, the bytes it wrote. Every scenario makes its files under [scratchDir].
 */
internal class StateBenchmarkScenarios(
    private val meter: AllocationMeter,
    private val scratchDir: File,
) {
    private var scratchCount = 0

    /**
     * Runs every scenario at each number of states in [stateCounts].
     */
    fun runAll(stateCounts: List<Int> = listOf(SDK_STATE_COUNT, MORE_STATES_COUNT)): List<StateMeasurement> =
        stateCounts.flatMap { stateCount ->
            StateCaptureMode.entries.flatMap { mode ->
                CHANGES_BEFORE.map { reportChange(mode, stateCount, it) } +
                    CHANGES_BEFORE.map { persistChange(mode, stateCount, it) } +
                    partChange(mode, stateCount, changesOfEachState = 0) +
                    partChange(mode, stateCount, changesOfEachState = CHANGES_OF_EACH_STATE) +
                    log(mode, stateCount, afterChange = false) +
                    log(mode, stateCount, afterChange = true) +
                    readPart(mode, stateCount)
            } +
                reportChangeWithWorker(stateCount, held = true) +
                reportChangeWithWorker(stateCount, held = false)
        }

    /**
     * What the reporting thread allocates to report one change, once [changesBefore] have been reported.
     */
    fun reportChange(mode: StateCaptureMode, stateCount: Int, changesBefore: Int): StateMeasurement {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            val harness = startedHarness(mode, stateCount, executor)
            repeat(changesBefore) { harness.change(it, VALUES[it % VALUES.size]) }
            harness.awaitWrites()
            val writtenBefore = harness.journalBytes()
            val allocated = measure(REPORTS) { harness.change(changesBefore + it, VALUES[(changesBefore + it) % VALUES.size]) }
            harness.awaitWrites()
            val written = if (mode == StateCaptureMode.RECORDER) (harness.journalBytes() - writtenBefore) / REPORTS.toDouble() else NOT_MEASURED
            return measurement("report_change_after_$changesBefore", mode, stateCount, allocated, written)
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * What the thread that writes to the device allocates and writes to persist one change, once [changesBefore] have
     * been persisted. Where each state has a span, persisting a change rewrites every state's span as it then stands.
     */
    fun persistChange(mode: StateCaptureMode, stateCount: Int, changesBefore: Int): StateMeasurement {
        val directory = newPartDirectory()
        val target = SessionPartWriteTarget(lazyOf(scratchDir), CLOCK) { directory }
        return when (mode) {
            StateCaptureMode.RECORDER -> {
                val writer = StateJournalWriter(target, ERROR_HANDLER)
                writer.append(opening(stateCount))
                repeat(changesBefore) { writer.append(change(it, stateCount)) }
                val file = File(File(scratchDir, directory.dirName), StateBenchmarkHarness.JOURNAL_FILE_NAME)
                val before = file.length()
                val records = List(REPORTS) { change(changesBefore + it, stateCount) }
                val allocated = measure(REPORTS) { writer.append(records[it]) }
                val written = (file.length() - before) / REPORTS.toDouble()
                writer.close()
                measurement("persist_change_after_$changesBefore", mode, stateCount, allocated, written)
            }
            StateCaptureMode.SPAN_PER_STATE -> {
                val executor = Executors.newSingleThreadScheduledExecutor()
                try {
                    val harness = startedHarness(mode, stateCount, executor)
                    repeat(changesBefore) { harness.change(it, VALUES[it % VALUES.size]) }
                    val snapshots = harness.stateSpanSnapshots()
                    val writer = SpanSnapshotsWriter(target, ERROR_HANDLER)
                    val allocated = measure(SNAPSHOT_WRITES) { writer.write(snapshots) }
                    val written = File(scratchDir, directory.dirName).walkTopDown().filter(File::isFile).sumOf(File::length).toDouble()
                    measurement("persist_change_after_$changesBefore", mode, stateCount, allocated, written)
                } finally {
                    executor.shutdownNow()
                }
            }
        }
    }

    /**
     * What the thread that changes the session part allocates for the states' share of it, and what is written for a
     * part in which each state changed [changesOfEachState] times.
     */
    fun partChange(mode: StateCaptureMode, stateCount: Int, changesOfEachState: Int): StateMeasurement {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            val harness = startedHarness(mode, stateCount, executor)
            harness.changePart()
            harness.takeEndedStateSpans()
            harness.awaitWrites()
            val writtenBefore = harness.journalBytes()
            var objects = 0L
            var bytes = 0L
            var spanBytes = 0L
            repeat(PART_CHANGES) { part ->
                repeat(changesOfEachState * stateCount) { harness.change(it, VALUES[(part + it) % VALUES.size]) }
                val objectsBefore = meter.allocatedObjects()
                val bytesBefore = meter.allocatedBytes()
                harness.changePart()
                bytes += meter.allocatedBytes() - bytesBefore
                objects += meter.allocatedObjects() - objectsBefore
                if (mode == StateCaptureMode.SPAN_PER_STATE) {
                    spanBytes += bytesOfCompletedSpans(harness.takeEndedStateSpans())
                }
            }
            harness.awaitWrites()
            val written = when (mode) {
                StateCaptureMode.RECORDER -> harness.journalBytes() - writtenBefore
                StateCaptureMode.SPAN_PER_STATE -> spanBytes
            }
            val name = if (changesOfEachState == 0) "part_change_no_state_changed" else "part_change_each_state_changed_$changesOfEachState"
            return StateMeasurement(
                scenario = name,
                mode = mode.name,
                stateCount = stateCount,
                objectsPerOperation = perOperation(objects, PART_CHANGES),
                bytesAllocatedPerOperation = bytes / PART_CHANGES.toDouble(),
                bytesWrittenPerOperation = written / PART_CHANGES.toDouble(),
            )
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * What the reporting thread allocates to report one change through the recorder, with the thread that writes the
     * journal held up or free to run. A span for each state has no such thread, so it has no figure here.
     */
    fun reportChangeWithWorker(stateCount: Int, held: Boolean): StateMeasurement {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val release = CountDownLatch(1)
        try {
            val harness = startedHarness(StateCaptureMode.RECORDER, stateCount, executor)
            harness.awaitWrites()
            if (held) {
                executor.submit { release.await() }
            }
            val allocated = measure(REPORTS) { harness.change(it, VALUES[it % VALUES.size]) }
            val name = if (held) "report_change_worker_held" else "report_change_worker_idle"
            return measurement(name, StateCaptureMode.RECORDER, stateCount, allocated, NOT_MEASURED)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    /**
     * What the logging thread allocates for one log, and the size of what the log says of state in what Embrace is
     * sent: either with unchanged state since the previous log, or, with [afterChange], right after a change.
     */
    fun log(mode: StateCaptureMode, stateCount: Int, afterChange: Boolean): StateMeasurement {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            val harness = startedHarness(mode, stateCount, executor)
            repeat(stateCount) { harness.change(it, VALUES[it]) }
            harness.log(MESSAGE)
            var objects = 0L
            var bytes = 0L
            repeat(LOGS) {
                if (afterChange) {
                    // offset from the values set above, so that none of these repeats the value its state holds
                    harness.change(it, VALUES[(stateCount + it) % VALUES.size])
                }
                val objectsBefore = meter.allocatedObjects()
                val bytesBefore = meter.allocatedBytes()
                harness.log(MESSAGE)
                bytes += meter.allocatedBytes() - bytesBefore
                objects += meter.allocatedObjects() - objectsBefore
            }
            val stateBytes = harness.takeLogs().last().stateAttributeBytes()
            return StateMeasurement(
                scenario = if (afterChange) "first_log_after_change" else "log_no_change_since_last",
                mode = mode.name,
                stateCount = stateCount,
                objectsPerOperation = perOperation(objects, LOGS),
                bytesAllocatedPerOperation = bytes / LOGS.toDouble(),
                bytesWrittenPerOperation = stateBytes.toDouble(),
            )
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * What the reading thread allocates to read back what a part holds of its states, and the size of what it reads,
     * for a part in which each state changed [CHANGES_READ_BACK] times.
     */
    fun readPart(mode: StateCaptureMode, stateCount: Int): StateMeasurement {
        val directory = newPartDirectory()
        val target = SessionPartWriteTarget(lazyOf(scratchDir), CLOCK) { directory }
        val reconstruction = SessionReconstructionService(lazyOf(scratchDir), ERROR_HANDLER)
        val changes = CHANGES_READ_BACK * stateCount
        when (mode) {
            StateCaptureMode.RECORDER -> {
                val writer = StateJournalWriter(target, ERROR_HANDLER)
                writer.append(opening(stateCount))
                repeat(changes) { writer.append(change(it, stateCount)) }
                writer.append(close(changes, stateCount))
                writer.close()
            }
            StateCaptureMode.SPAN_PER_STATE -> {
                val executor = Executors.newSingleThreadScheduledExecutor()
                try {
                    val harness = startedHarness(mode, stateCount, executor)
                    repeat(changes) { harness.change(it, VALUES[it % VALUES.size]) }
                    harness.changePart()
                    SessionMetadataWriter(
                        target = target,
                        metadataSource = { EnvelopeMetadata(userId = "user") },
                        resourceSource = { EnvelopeResource(appVersion = "1.0") },
                        envelopeVersion = ENVELOPE_VERSION,
                        envelopeType = ENVELOPE_TYPE,
                        sharedLibSymbolMappingSource = { null },
                        errorHandler = ERROR_HANDLER,
                    ).write()
                    CompletedSpansWriter(target, ERROR_HANDLER).write(harness.takeEndedStateSpans())
                } finally {
                    executor.shutdownNow()
                }
            }
        }
        val read: () -> Boolean = when (mode) {
            StateCaptureMode.RECORDER -> { -> reconstruction.readStateJournal(directory) is StateJournalRead.Read }
            StateCaptureMode.SPAN_PER_STATE -> { -> reconstruction.reconstruct(directory)?.envelope?.data?.spans?.size == stateCount }
        }
        check(read()) { "The part did not read back" }
        val allocated = measure(READS) { read() }
        val size = File(scratchDir, directory.dirName).walkTopDown().filter(File::isFile).sumOf(File::length)
        return measurement("read_part_back", mode, stateCount, allocated, size.toDouble())
    }

    private fun startedHarness(mode: StateCaptureMode, stateCount: Int, executor: ScheduledExecutorService): StateBenchmarkHarness {
        val harness = StateBenchmarkHarness(mode, stateCount, File(scratchDir, "sessions-${scratchCount++}"), executor)
        harness.start()
        // the first uses of each path load classes and fill caches, which is not what any one operation costs
        repeat(WARM_UP) { harness.change(it, VALUES[it % VALUES.size]) }
        harness.log(MESSAGE)
        harness.takeLogs()
        return harness
    }

    /**
     * What the calling thread allocated for each of [operations] runs of [operation], as objects and as bytes.
     */
    private inline fun measure(operations: Int, operation: (Int) -> Unit): Pair<Double, Double> {
        val objectsBefore = meter.allocatedObjects()
        val bytesBefore = meter.allocatedBytes()
        for (index in 0 until operations) {
            operation(index)
        }
        val bytes = meter.allocatedBytes() - bytesBefore
        val objects = meter.allocatedObjects() - objectsBefore
        return perOperation(objects, operations) to bytes / operations.toDouble()
    }

    private fun perOperation(objects: Long, operations: Int): Double =
        if (meter.allocatedObjects() < 0) NOT_MEASURED else objects / operations.toDouble()

    private fun measurement(
        scenario: String,
        mode: StateCaptureMode,
        stateCount: Int,
        allocated: Pair<Double, Double>,
        written: Double,
    ) = StateMeasurement(scenario, mode.name, stateCount, allocated.first, allocated.second, written)

    private fun bytesOfCompletedSpans(spans: List<Span>): Long {
        val directory = newPartDirectory()
        CompletedSpansWriter(SessionPartWriteTarget(lazyOf(scratchDir), CLOCK) { directory }, ERROR_HANDLER).write(spans)
        return File(scratchDir, directory.dirName).walkTopDown().filter(File::isFile).sumOf(File::length)
    }

    private fun newPartDirectory(): SessionPartDirectory {
        val directory = SessionPartDirectory(
            timestamp = PART_TIMESTAMP + scratchCount++,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        File(scratchDir, directory.dirName).mkdirs()
        return directory
    }

    private fun opening(stateCount: Int) = StateJournalRecord.Opening(
        processIdentifier = "benchmark-process",
        sequence = stateCount.toLong(),
        partStartTimeMs = PART_TIMESTAMP,
        values = List(stateCount) { StateValue(StateBenchmarkHarness.STATE_PREFIX + it, BenchmarkStateDataSource.FIRST_VALUE, false) },
        notInSessionCounts = emptyList(),
    )

    private fun change(index: Int, stateCount: Int) = StateJournalRecord.Change(
        sequence = stateCount + index + 1L,
        timestampMs = PART_TIMESTAMP,
        name = StateBenchmarkHarness.STATE_PREFIX + index % stateCount,
        value = VALUES[index % VALUES.size],
        generated = false,
        attributes = emptyList(),
    )

    private fun close(changes: Int, stateCount: Int) = StateJournalRecord.Close(
        sequence = stateCount + changes.toLong(),
        refusedChanges = 0,
        globalLimit = null,
        tallies = List(stateCount) { StateTally(StateBenchmarkHarness.STATE_PREFIX + it, 0, 0, null, null, null) },
    )

    /**
     * The size of what a log says of state: the keys and values of its attributes that hold state, as characters.
     */
    private fun Log.stateAttributeBytes(): Int = attributes.orEmpty()
        .filter { it.key.orEmpty().startsWith(RECORDER_STEM) || it.key.orEmpty().startsWith(SPAN_STEM) }
        .sumOf { it.key.orEmpty().length + it.data.orEmpty().length }

    companion object {
        const val SDK_STATE_COUNT: Int = 3
        const val MORE_STATES_COUNT: Int = 10
        const val NOT_MEASURED: Double = -1.0
        val CHANGES_BEFORE: List<Int> = listOf(50, 500, 1_500, 5_000)

        private const val CHANGES_OF_EACH_STATE = 5
        private const val CHANGES_READ_BACK = 50
        private const val REPORTS = 200
        private const val SNAPSHOT_WRITES = 20
        private const val PART_CHANGES = 20
        private const val LOGS = 200
        private const val READS = 20
        private const val WARM_UP = 30
        private const val PART_TIMESTAMP = 1_700_000_000_000L
        private const val MESSAGE = "a log message"
        private const val RECORDER_STEM = "emb.app.state."
        private const val SPAN_STEM = "emb.state."
        private const val ENVELOPE_VERSION = "0.1.0"
        private const val ENVELOPE_TYPE = "spans"

        private val CLOCK = FakeClock()
        private val ERROR_HANDLER = FakeErrorHandler(throwOnSdkError = false)

        // made ahead of the measurements, so that building a value is not counted as part of reporting it
        private val VALUES: List<String> = List(64) { "value-${it + 1}" }
    }
}
