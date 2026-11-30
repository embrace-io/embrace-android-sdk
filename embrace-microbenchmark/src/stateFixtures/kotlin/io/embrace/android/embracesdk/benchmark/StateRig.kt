package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.behavior.BehaviorThresholdCheck
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import java.lang.reflect.Proxy
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateRecordingMode
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.capture.state.StateRecorder
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.AppStateReader
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * The recording setup a benchmark measures: the recorder with production limits, the recorder with limits raised, or
 * the per-state span setup (limits raised so long histories can be measured).
 */
internal enum class StateMode {
    NEW,
    NEW_UNCAPPED,
    OLD,
    ;

    val isNew: Boolean
        get() = this != OLD
}

/**
 * What the journal's worker does: nothing, because a task holds it, so only the thread that hands records over does work;
 * run what it is given on its own thread; or run it on the calling thread, so that the write is part of the call.
 */
internal enum class WorkerKind { HELD, FREE, INLINE }

internal class BenchWorker(private val kind: WorkerKind) : AutoCloseable {
    private val release = CountDownLatch(1)
    private val executor: ScheduledThreadPoolExecutor = when (kind) {
        WorkerKind.INLINE -> object : ScheduledThreadPoolExecutor(1) {
            override fun submit(task: Runnable): Future<*> {
                task.run()
                return CompletableFuture.completedFuture(null)
            }
        }
        else -> ScheduledThreadPoolExecutor(1, ThreadFactory { Thread(it, "bench-journal").apply { isDaemon = true } })
    }

    init {
        if (kind == WorkerKind.HELD) {
            executor.submit(Runnable { release.await() })
        }
    }

    val worker: BackgroundWorker = BackgroundWorker(executor)

    /**
     * Returns once a worker free to run has done everything handed to it.
     */
    fun awaitIdle() {
        if (kind == WorkerKind.FREE) {
            executor.submit(Runnable { }).get()
        }
    }

    override fun close() {
        // drop what is queued before letting the holding task go, so that nothing queued runs on this worker's thread
        // while a benchmark goes on measuring, and wait for the thread to end
        executor.shutdownNow()
        release.countDown()
        executor.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)
    }
}

internal class BenchState(initial: String, name: String) : SchemaType.State<String>(initial, name)

/**
 * A state named `state-<index>` that takes strings.
 */
internal class BenchStateDataSource(
    args: InstrumentationArgs,
    index: Int,
    maxTransitions: Int,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { BenchState(it, "state-$index") },
    defaultValue = "initial",
    maxTransitions = maxTransitions,
)

/**
 * A clock that stands still until it is told otherwise.
 */
internal class BenchClock(private var time: Long = 1_726_739_283_136L) : Clock {
    override fun now(): Long = time
}

/**
 * The arguments a state's data source reads: the clock, the error handler, the telemetry destination, the telemetry service,
 * the event bus and the session part id. Nothing else is asked of them, so nothing else is answered.
 */
private fun benchArgs(
    clock: Clock,
    errorHandler: io.embrace.android.embracesdk.internal.logging.ErrorHandler,
    destination: TelemetryDestination,
    eventBus: EventBus,
): InstrumentationArgs {
    val config = BenchmarkConfigService(BehaviorThresholdCheck { "benchmark" }, RemoteConfig())
    return Proxy.newProxyInstance(
        InstrumentationArgs::class.java.classLoader,
        arrayOf(InstrumentationArgs::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getClock" -> clock
            "getErrorHandler" -> errorHandler
            "getDestination" -> destination
            "getTelemetryService" -> TelemetryDestinationHarness.NoopInternalTelemetryService
            "getEventBus" -> eventBus
            "getConfigService" -> config
            "sessionPartId" -> "part"
            else -> null
        }
    } as InstrumentationArgs
}

private object LiftedLimits : OtelLimitsConfig by OtelLimitsConfigImpl {
    override fun getMaxSystemEventCount(): Int = LIFTED_LIMIT
}

private object IdleLogExporter : LogRecordExporter {
    override suspend fun export(telemetry: List<LogRecordData>) = OperationResultCode.Success
    override suspend fun forceFlush() = OperationResultCode.Success
    override suspend fun shutdown() = OperationResultCode.Success
}

internal const val LIFTED_LIMIT = 1_000_000

private const val CLOSE_WAIT_SECONDS = 5L

/**
 * Everything one state benchmark runs against: [stateCount] states recorded the way [mode] says, their data sources, the
 * journal's writer and worker, and a telemetry destination that makes the logs. Every timestamp comes from [clock], which
 * stands still.
 *
 * [resetState] throws away the recording and begins another, so a benchmark can start each stretch of iterations from the
 * same history.
 */
internal class StateRig(
    val mode: StateMode,
    val stateCount: Int,
    private val workerKind: WorkerKind,
    private val scratch: File,
    private val recordLogs: Boolean = false,
    private val appExporter: Boolean = false,
    private val globalLimit: Int = StateRecorder.GLOBAL_CHANGE_LIMIT,
) : AutoCloseable {

    val clock = BenchClock()
    val errorHandler = ErrorHandlerImpl(clock::now, ::androidLogcat)

    lateinit var recorder: StateRecorder
        private set
    lateinit var dataSources: List<BenchStateDataSource>
        private set
    lateinit var writer: StateJournalWriter
        private set
    private lateinit var journalWorker: BenchWorker

    private var partCounter = 0
    private var directory: SessionPartDirectory = SessionPartDirectory(clock.now(), "uuid", "user", "part")
    private val target = SessionPartWriteTarget(lazy { scratch }, clock) { directory }

    private val reader = object : AppStateReader {
        override fun current(): StateSnapshot = recorder.current()
        override fun snapshotAt(timeMs: Long): StateSnapshot? = recorder.snapshotAt(timeMs)
    }

    val harness = TelemetryDestinationHarness(
        useKotlinSdk = true,
        clock = clock,
        otelLimits = LiftedLimits,
        externalOtelConfig = ExternalOtelConfig().apply { if (appExporter) addLogExporter(IdleLogExporter) },
        eventMetadata = if (recordLogs && !mode.isNew) ({ oldStateAttributes() }) else ({ emptyMap() }),
        stateCapture = if (recordLogs && mode.isNew) {
            OtelStateCapture(reader, appReceivesLogs = appExporter, verboseSpans = false)
        } else {
            null
        },
    )

    private val flips = BooleanArray(stateCount)
    private val counts = IntArray(stateCount)

    /**
     * Where a change's value comes from, by state and by how many times that state has changed, when it is not one of two
     * short values in turn.
     */
    var valueFor: ((state: Int, count: Int) -> String)? = null
    private var next = 0

    /**
     * The state the last [change] changed.
     */
    var lastChanged = 0
        private set

    private var spans: Array<EmbraceSdkSpan?> = arrayOfNulls(stateCount)

    init {
        scratch.mkdirs()
    }

    /**
     * Begins a recording with every state at its first value and the journal open.
     */
    fun resetState() {
        if (::journalWorker.isInitialized) {
            journalWorker.close()
        }
        journalWorker = BenchWorker(workerKind)
        spans = arrayOfNulls(stateCount)
        flips.fill(false)
        counts.fill(0)
        next = 0
        val limit = if (mode == StateMode.NEW) DEFAULT_STATE_LIMIT else LIFTED_LIMIT
        recorder = StateRecorder(
            clock,
            TelemetryDestinationHarness.NoopInternalTelemetryService,
            errorHandler,
            events = null,
            globalLimit = if (mode == StateMode.NEW) globalLimit else LIFTED_LIMIT,
        )
        val bus = EventBus(errorHandler)
        if (mode.isNew) {
            bus.addHandler(StateDeclaration.KEY) { recorder.onDeclaration(it) }
            bus.addHandler(StateUpdate.KEY) { recorder.onUpdate(it) }
            bus.emitState(StateRecordingMode.KEY, StateRecordingMode(processStartMs = 0))
        } else {
            harness.currentSessionPartSpan.endSession(true)
            harness.spanRepository.clearCompletedEmbraceSpans()
        }
        val args = benchArgs(clock, errorHandler, harness.destination, bus)
        dataSources = List(stateCount) { BenchStateDataSource(args, it, limit) }
        dataSources.forEach { it.onDataCaptureEnabled() }
        if (mode.isNew) {
            newPartDirectory()
            writer = newWriter()
            recorder.begin(writer, clock.now())
        }
    }

    fun target(): SessionPartWriteTarget = target

    fun newWriter(): StateJournalWriter = StateJournalWriter(target, journalWorker.worker, errorHandler)

    /**
     * Points the journal writers at a directory no journal has used.
     */
    fun newPartDirectory(): File {
        directory = SessionPartDirectory(clock.now(), "uuid", "user", "part-${partCounter++}")
        return File(scratch, directory.dirName).also { it.mkdirs() }
    }

    fun awaitJournalIdle() = journalWorker.awaitIdle()

    /**
     * The bytes of the journal the current part directory holds.
     */
    fun journalBytes(): ByteArray = File(scratch, directory.dirName).listFiles().orEmpty().single().readBytes()

    /**
     * Changes the next state, in turn, to the value it does not hold.
     */
    fun change() {
        val i = next
        next = if (i + 1 == stateCount) 0 else i + 1
        flips[i] = !flips[i]
        lastChanged = i
        val value = valueFor?.invoke(i, counts[i]++) ?: if (flips[i]) VALUE_A else VALUE_B
        dataSources[i].onStateChange(value, clock.now())
    }

    fun changeEach(times: Int) {
        repeat(times * stateCount) { change() }
    }

    /**
     * A session part change, as the states see it: the new way hands the recorder the next part's journal, the old way ends
     * every state's span and starts the next part's.
     */
    fun partChange() {
        if (mode.isNew) {
            recorder.switchTo(newWriter(), clock.now())
        } else {
            dataSources.forEach { it.onPreSessionEnd() }
            dataSources.forEach { it.onPostSessionChange() }
        }
    }

    /**
     * Lets go of the spans a part change ended, which nothing would flush in a run of many part changes.
     */
    fun releaseEndedSpans() {
        harness.spanRepository.flushOtelSpans()
        harness.spanRepository.clearCompletedEmbraceSpans()
    }

    /**
     * Ends the part the old way and returns every span it made for a state.
     */
    fun endPartOldWay(): List<Span> {
        dataSources.forEach { it.onPreSessionEnd() }
        val sessionSpanId = checkNotNull(harness.currentSessionPartSpan.current()?.spanId)
        return harness.currentSessionPartSpan.endSession(false).filterNot { it.spanId == sessionSpanId }
    }

    /**
     * The span the old way holds open for state [index].
     */
    fun stateSpan(index: Int): EmbraceSdkSpan = spans[index] ?: harness.spanRepository.getActiveEmbraceSpans()
        .first { it.snapshot()?.name?.endsWith("state-$index") == true }
        .also { spans[index] = it }

    private fun oldStateAttributes(): Map<String, String> {
        val states = mutableMapOf<String, Any>()
        dataSources.forEach {
            if (it.isActive()) {
                states.putAll(it.currentStateAttributes())
            }
        }
        return buildMap { states.forEach { put(it.key, it.value.toString()) } }
    }

    override fun close() {
        if (::journalWorker.isInitialized) {
            journalWorker.close()
        }
        scratch.deleteRecursively()
    }

    companion object {
        const val VALUE_A = "value-a"
        const val VALUE_B = "value-b"
        const val DEFAULT_STATE_LIMIT = 100
    }
}
