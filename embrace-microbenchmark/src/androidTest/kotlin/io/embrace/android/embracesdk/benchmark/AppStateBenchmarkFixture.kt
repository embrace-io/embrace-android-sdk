package io.embrace.android.embracesdk.benchmark

import androidx.test.platform.app.InstrumentationRegistry
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.otel.state.StateReplayEmitter
import io.embrace.android.embracesdk.internal.otel.state.StateRendering
import io.embrace.android.embracesdk.internal.session.orchestrator.PartStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile
import io.embrace.android.embracesdk.internal.state.StateCaptureSettings
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A worker whose thread can be held, so that what is submitted to it waits and the thread that submits it is the only one that does
 * work in a measured stretch. [flush] lets everything submitted run and holds the worker again.
 */
internal class HeldWorker : AutoCloseable {

    private val executor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "held-worker").apply { isDaemon = true }
    }

    val worker: BackgroundWorker = BackgroundWorker(executor)

    @Volatile
    private var gate = CountDownLatch(0)

    fun hold() {
        val held = CountDownLatch(1)
        gate = held
        executor.submit { held.await() }
    }

    fun release() {
        gate.countDown()
        executor.submit { }.get()
    }

    fun flush() {
        release()
        hold()
    }

    override fun close() {
        release()
        executor.shutdownNow()
    }
}

/**
 * An executor that runs what it is given on the calling thread, so that a worker's work is counted on the thread being measured.
 */
internal class InlineExecutor : AbstractExecutorService(), ScheduledExecutorService {
    override fun execute(command: Runnable) = command.run()
    override fun shutdown() = Unit
    override fun shutdownNow(): List<Runnable> = emptyList()
    override fun isShutdown(): Boolean = false
    override fun isTerminated(): Boolean = false
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = unsupported()
    override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> = unsupported()
    override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
        unsupported()
    override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        unsupported()

    private fun <T> unsupported(): T = throw UnsupportedOperationException()
}

/**
 * An app's log exporter that does nothing with what it is given.
 */
internal object NoopLogExporter : LogRecordExporter {
    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = OperationResultCode.Success
    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * A state data source that reports to the recorder, with no limit of its own, as every state does in these benchmarks.
 */
internal class BenchStateDataSource(args: InstrumentationArgs, name: String) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { initial -> BenchState(name, initial) },
    defaultValue = "initial",
    maxTransitions = Int.MAX_VALUE,
)

private class BenchState(name: String, initial: String) : SchemaType.State<String>(initial, name)

/**
 * What a benchmark of state recording runs against: the real recorder, fed by data sources through the event bus as the SDK feeds
 * it, with [stateCount] states, and a journal that is open for a session part.
 */
internal class RecordingFixture(val stateCount: Int, private val mode: Mode = Mode.JOURNAL) : AutoCloseable {

    enum class Mode {
        /** A journal written by a worker that is held, with no replay. */
        JOURNAL,

        /** The same, with the replay queuing its events and its own worker held. */
        REPLAY_QUEUED,

        /** A journal that appends at once, with the replay building and emitting its events on the reporting thread. */
        REPLAY_EMITTED,
    }

    private class Part(val journal: PartStateJournal, val dir: File)

    val clock = FakeClock()
    val journalWorker = HeldWorker().also(HeldWorker::hold)
    private val replayWorker: HeldWorker? = if (mode == Mode.REPLAY_QUEUED) HeldWorker().also(HeldWorker::hold) else null
    private val root = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "app-state-bench-${System.nanoTime()}",
    ).apply { mkdirs() }

    private var harness: TelemetryDestinationHarness? = null

    private val replay: StateReplayEmitter? = when (mode) {
        Mode.JOURNAL -> null
        Mode.REPLAY_QUEUED -> newReplay(checkNotNull(replayWorker).worker)
        Mode.REPLAY_EMITTED -> newReplay(BackgroundWorker(InlineExecutor()))
    }

    val recorder = StateRecorder(clock, replay = replay, globalLimit = Int.MAX_VALUE)

    private val sources: List<BenchStateDataSource>
    private val valuesA = Array(stateCount) { "value-a-$it" }
    private val valuesB = Array(stateCount) { "value-b-$it" }
    private var reports = 0L
    private val finished = ArrayList<Part>()
    private var partCount = 0

    /** The journal open for the part now, where there is one. */
    var currentJournal: PartStateJournal? = null
        private set

    /** The folder of the part now. */
    var currentDir: File? = null
        private set

    init {
        if (replay != null) {
            harness = TelemetryDestinationHarness(
                useKotlinSdk = true,
                clock = clock,
                stateSource = recorder,
                stateRendering = StateRendering.ASSOCIATION,
                appHasLogReceiver = true,
                appLogExporters = listOf(NoopLogExporter),
            )
        }
        val args = FakeInstrumentationArgs(
            clock = clock,
            stateCapture = StateCaptureSettings(enabled = true, processStartMs = 0),
        )
        args.eventBus.addHandler(StateChannels.DECLARATIONS, recorder.declarationHandler)
        args.eventBus.addHandler(StateChannels.UPDATES, recorder.updateHandler)
        sources = (0 until stateCount).map { index ->
            BenchStateDataSource(args, benchmarkStateName(index)).also { it.onDataCaptureEnabled() }
        }
    }

    private fun newReplay(worker: BackgroundWorker) = StateReplayEmitter(
        worker = worker,
        otelSupplier = { checkNotNull(harness).otelSdk },
        clock = clock,
        processIdentifierSupplier = { "benchmark-process" },
        rendering = StateRendering.ASSOCIATION,
    )

    /**
     * Reports a change of the next state, round robin, to a value it has not just had, through its data source.
     */
    fun report() {
        val n = reports++
        val state = (n % stateCount).toInt()
        val text = if ((n / stateCount) % 2 == 0L) valuesA[state] else valuesB[state]
        sources[state].onStateChange(text, clock.now())
    }

    fun newDir(): File = File(root, "part-${partCount++}").apply { mkdirs() }

    /**
     * Starts a part with its own journal, and makes [priorChanges] changes in it.
     */
    fun startPart(priorChanges: Int) {
        if (mode == Mode.REPLAY_EMITTED) {
            recorder.switchJournal(DiscardingJournal, clock.now())
        } else {
            val dir = newDir()
            val journal = PartStateJournal(
                file = StateJournalFile(dir),
                worker = journalWorker.worker,
                counter = StateCounter.NONE,
                onProgress = { replay?.onJournalProgress() },
            )
            finished.add(Part(journal, dir))
            currentJournal = journal
            currentDir = dir
            recorder.switchJournal(journal, clock.now())
        }
        repeat(priorChanges) { report() }
    }

    /**
     * Takes over parts a benchmark started itself, the last of which is the one now open.
     */
    fun adopt(journals: Array<PartStateJournal?>, dirs: Array<File?>, count: Int) {
        for (i in 0 until count) {
            finished.add(Part(checkNotNull(journals[i]), checkNotNull(dirs[i])))
        }
        if (count > 0) {
            currentJournal = journals[count - 1]
            currentDir = dirs[count - 1]
        }
    }

    /**
     * Lets every queued write and every replayed event run, and removes the parts that are over. Only for use between measured
     * stretches.
     */
    fun settle() {
        journalWorker.flush()
        replayWorker?.flush()
        val parts = finished.iterator()
        while (parts.hasNext()) {
            val part = parts.next()
            if (part.journal !== currentJournal) {
                part.journal.seal()
                part.dir.deleteRecursively()
                parts.remove()
            }
        }
    }

    override fun close() {
        journalWorker.close()
        replayWorker?.close()
        root.deleteRecursively()
    }
}

/**
 * Log records as the pipeline hands them to an app's processor, each made before any state was recorded for it and so with no stamp.
 */
internal class LogRecords(fixture: RecordingFixture) {

    private var captured: ReadWriteLogRecord? = null

    private val harness = TelemetryDestinationHarness(
        useKotlinSdk = true,
        clock = fixture.clock,
        appLogProcessors = listOf(FakeLogRecordProcessor { captured = it }),
    )

    private var made = 0

    fun next(): ReadWriteLogRecord {
        harness.destination.addLog(
            schemaType = SchemaType.Log(TelemetryAttributes(customAttributes = mapOf("test-key" to "test-value"))),
            severity = LogSeverity.INFO,
            message = "a log message of the app",
        )
        if (++made % SINK_FLUSH_PERIOD == 0) {
            harness.logSink.flushBatch()
        }
        return checkNotNull(captured) { "the pipeline did not hand the log to the app's processor" }
    }

    private companion object {
        const val SINK_FLUSH_PERIOD = 256
    }
}
