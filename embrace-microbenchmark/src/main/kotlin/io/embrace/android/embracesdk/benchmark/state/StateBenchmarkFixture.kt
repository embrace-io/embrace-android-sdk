package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.benchmark.BenchmarkConfigService
import io.embrace.android.embracesdk.benchmark.TelemetryDestinationHarness
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.NormalizedIntervalClock
import io.embrace.android.embracesdk.internal.config.behavior.BehaviorThresholdCheck
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.changelog.ChangeLogBuilder
import io.embrace.android.embracesdk.internal.state.declaration.StateChannels
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File

/**
 * The parts of the SDK that capture state, put together as the SDK puts them together, with [stateCount] states of the benchmarks'
 * own, for state capture v2 where [v2] or v1 otherwise. Each session part's journal is a real file under [dir], written by a worker
 * that runs as [workerMode] says. The app has no exporter or processor of its own, so v2 builds no replay and no plain form.
 */
internal class StateBenchmarkFixture(
    stateCount: Int,
    private val v2: Boolean,
    workerMode: JournalWorkerMode,
    private val dir: File,
) : AutoCloseable {

    private val clock: Clock = NormalizedIntervalClock()
    private val errorHandler: ErrorHandler = ErrorHandlerImpl(clock::now, ::androidLogcat)
    private val telemetryService = TelemetryDestinationHarness.NoopInternalTelemetryService
    private val executor = workerMode.executor()
    private val worker = BackgroundWorker(executor)
    private val recorder: StateRecorder? = if (v2) {
        StateRecorder(clock, telemetryService, { PROCESS_IDENTIFIER }, events = null)
    } else {
        null
    }
    private val harness = TelemetryDestinationHarness(
        useKotlinSdk = true,
        clock = clock,
        eventMetadataProvider = ::v1StateAttributes,
        stateCaptureProvider = { recorder?.let { OtelStateCapture(it, rendering = null) } },
    )
    private val dataSources: List<BenchmarkStateDataSource>
    private val logType = SchemaType.Log(TelemetryAttributes())
    private var parts = 0
    private var preparedJournal: StateJournalWriter? = null

    /** The journal of each part this fixture has opened, in order. */
    val journals: MutableList<File> = mutableListOf()

    init {
        val eventBus = EventBus(errorHandler)
        recorder?.let {
            eventBus.addHandler(StateChannels.DECLARATIONS, it::declare)
            eventBus.addHandler(StateChannels.UPDATES, it::update)
        }
        val configService = BenchmarkConfigService(
            thresholdCheck = BehaviorThresholdCheck { DEVICE_ID },
            remoteConfig = RemoteConfig(),
            stateCaptureV2Enabled = v2,
        )
        val args = BenchmarkInstrumentationArgs(harness.destination, configService, clock, eventBus, errorHandler, telemetryService)
        dataSources = List(stateCount) { BenchmarkStateDataSource(args, "state-$it") }
        dataSources.forEach(BenchmarkStateDataSource::onDataCaptureEnabled)
        preparePart()
        changePart()
    }

    /** Reports [value] for the state at [index] now, from its data source. */
    fun report(index: Int, value: String) {
        dataSources[index].onStateChange(value, clock.now())
    }

    /** Readies what the next part change needs but the change itself, so that a benchmark measures nothing else. */
    fun preparePart() {
        if (recorder == null) {
            return
        }
        parts++
        val directory = SessionPartDirectory(
            timestamp = clock.now(),
            uuid = "c2610cd1-389f-422a-bfbc-${"%012d".format(parts)}",
            userSessionId = USER_SESSION_ID,
            sessionPartId = "%032d".format(parts),
        )
        val partDir = File(dir, directory.dirName).apply { mkdirs() }
        journals.add(File(partDir, JOURNAL_FILE_NAME))
        preparedJournal = StateJournalWriter(
            target = SessionPartWriteTarget(lazy { dir }, clock) { directory },
            directory = directory,
            worker = worker,
            errorHandler = errorHandler,
            onStopped = {},
        )
    }

    /** Ends the part in progress and starts the next, as far as state is concerned. */
    fun changePart() {
        val recorder = recorder
        if (recorder != null) {
            recorder.changePart(checkNotNull(preparedJournal), clock.now())
            preparedJournal = null
        } else {
            dataSources.forEach(BenchmarkStateDataSource::onPreSessionEnd)
            dataSources.forEach(BenchmarkStateDataSource::onPostSessionChange)
        }
    }

    /** Logs [message] through the SDK's log pipeline, which stamps it with state. */
    fun log(message: String) {
        harness.destination.addLog(logType, LogSeverity.INFO, message, isPrivate = false, timestampMs = null, deadProcessState = null)
    }

    /** The packed stamp a log made now carries, or null where v2 does not run or no state has a value. */
    fun currentPacked(): String? = recorder?.current()?.takeUnless { it.isEmpty }?.packed()

    /** Reads [journal] back and builds its change log, as delivery does. */
    fun readBack(journal: File): Span? {
        val outcome = StateJournalReader(errorHandler).read(journal) as? JournalReadOutcome.Readable ?: return null
        return ChangeLogBuilder().build(outcome.journal, PART_SPAN)
    }

    override fun close() {
        executor.shutdownNow()
    }

    // what v1 adds to every log, as the SDK's log metadata does
    private fun v1StateAttributes(): Map<String, String> = dataSources
        .flatMap { it.currentStateAttributes().entries }
        .associate { it.key to it.value.toString() }

    private companion object {
        const val PROCESS_IDENTIFIER = "benchmark-process"
        const val DEVICE_ID = "benchmark-device"
        const val USER_SESSION_ID = "FEDCBA9876543210FEDCBA9876543210"
        const val JOURNAL_FILE_NAME = "state_journal.pb"

        val PART_SPAN = Span(
            traceId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            spanId = "bbbbbbbbbbbbbbbb",
            name = "emb-session",
            startTimeNanos = 1_000_000_000L,
            endTimeNanos = 9_000_000_000L,
            attributes = listOf(
                Attribute("emb.process_identifier", PROCESS_IDENTIFIER),
                Attribute("emb.session_part_id", "00000000000000000000000000000001"),
                Attribute("emb.user_session_id", USER_SESSION_ID),
            ),
        )
    }
}
