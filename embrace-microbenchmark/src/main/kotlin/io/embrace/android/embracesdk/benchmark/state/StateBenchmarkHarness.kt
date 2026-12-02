package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.benchmark.BenchmarkConfigService
import io.embrace.android.embracesdk.benchmark.TelemetryDestinationHarness
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.NormalizedIntervalClock
import io.embrace.android.embracesdk.internal.config.behavior.BehaviorThresholdCheck
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.state.StateOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.StateReplay
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorderImpl
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.logging.export.LogRecordExporter

/**
 * Real state data sources reporting into either version of state capture, wired as the SDK wires them: in v1 each state makes a
 * span for each part through the telemetry destination, and in v2 each declares its state and reports over the event bus to the
 * recorder, which hands records to whichever journal a part opened with.
 *
 * Values alternate between two texts for each state and reports go round the states in turn, so every report is a change and
 * each state takes an even share of them.
 *
 * [appLogExporter] stands for an app's own log exporter. With [replayEvents] as well, v2 replays each change to it as an event,
 * emitted on the thread that appends the journal record.
 */
internal class StateBenchmarkHarness(
    private val stateCount: Int,
    private val version: StateVersion,
    val clock: Clock = NormalizedIntervalClock(),
    appLogExporter: LogRecordExporter? = null,
    replayEvents: Boolean = false,
) : AutoCloseable {

    val errorHandler: ErrorHandler = ErrorHandlerImpl(clock::now, ::androidLogcat)
    private val eventBus = EventBus(errorHandler)
    private val registry = InstrumentationRegistryImpl(errorHandler)

    private val replay: StateReplay? = if (replayEvents && version == StateVersion.V2 && appLogExporter != null) {
        StateReplay(
            loggerProvider = { telemetry.sdkLogger },
            worker = BackgroundWorker(InlineScheduledExecutorService()),
            processIdentifierProvider = { PROCESS_IDENTIFIER },
            verbose = false,
            telemetryService = NoopTelemetryService,
            errorHandler = errorHandler,
        )
    } else {
        null
    }

    private val recorder: StateRecorderImpl? = when (version) {
        StateVersion.V1 -> null
        StateVersion.V2 -> StateRecorderImpl(clock, NoopTelemetryService, replay, { PROCESS_IDENTIFIER })
    }

    private val externalOtelConfig = ExternalOtelConfig().apply {
        appLogExporter?.let(::addLogExporter)
    }

    // state capture v2 needs the Kotlin OpenTelemetry SDK, so both versions run on it to compare like with like
    val telemetry: TelemetryDestinationHarness = TelemetryDestinationHarness(
        useKotlinSdk = true,
        clock = clock,
        stateConfig = recorder?.let { StateOtelConfig(it, null, externalOtelConfig) },
        eventMetadataProvider = ::stateMetadata,
        externalOtelConfig = externalOtelConfig,
    )

    private val args = BenchmarkInstrumentationArgs(
        configService = BenchmarkConfigService(
            thresholdCheck = BehaviorThresholdCheck { "benchmark-device" },
            remoteConfig = RemoteConfig(),
            stateCaptureV2Enabled = version == StateVersion.V2,
        ),
        destination = telemetry.destination,
        errorHandler = errorHandler,
        clock = clock,
        telemetryService = NoopTelemetryService,
        eventBus = eventBus,
        sessionPartIdSource = { BenchmarkPartFolder.PART_ID },
    )

    private val stateNames: List<String> = List(stateCount) { index -> STATE_NAMES.getOrElse(index) { "state-${index + 1}" } }
    private val values: List<Array<String>> = List(stateCount) { index -> STATE_VALUES.getOrElse(index) { DEFAULT_VALUES } }
    private val toggles = IntArray(stateCount)
    private var nextState = 0

    private lateinit var dataSources: List<BenchmarkStateDataSource>

    // one is enough, as it keeps nothing, and making one per part would be measured in v1 too
    private val discardingJournal = DiscardingStateJournal()

    init {
        recorder?.let { recorder ->
            eventBus.addHandler(StateDeclaration.KEY) { recorder.onDeclaration(it) }
            eventBus.addHandler(StateUpdate.KEY) { recorder.onUpdate(it) }
        }
    }

    /**
     * Opens the first part, then starts every state's capture in it, as a process that starts in the foreground does.
     */
    fun start(journal: StateJournal = discardingJournal) {
        recorder?.switchJournal(journal, clock.now())
        dataSources = stateNames.mapIndexed { index, name ->
            checkNotNull(registry.add { BenchmarkStateDataSource(args, name, values[index][0], STATE_LIMIT) })
        }
    }

    /**
     * Reports the next state's other value.
     */
    fun reportChange() {
        val index = nextState
        nextState = (index + 1) % stateCount
        val toggle = toggles[index] xor 1
        toggles[index] = toggle
        dataSources[index].onStateChange(values[index][toggle], clock.now())
    }

    fun reportChanges(count: Int) {
        repeat(count) { reportChange() }
    }

    /**
     * The records v2's recorder would make for the next [count] changes, numbered from [firstSeq], for a benchmark that hands
     * records to a journal itself.
     */
    fun changeRecords(count: Int, firstSeq: Long): List<StateJournalRecord.Change> = List(count) { offset ->
        val index = offset % stateCount
        StateJournalRecord.Change(
            seq = firstSeq + offset,
            timeMs = clock.now(),
            name = stateNames[index],
            value = values[index][(offset / stateCount + 1) % 2],
            generated = false,
            attributes = emptyMap(),
        )
    }

    /**
     * What state capture does as a part ends. v1 ends each state's span; v2 does nothing, as the ended part's journal stays open
     * until the next part opens.
     */
    fun endPart() {
        if (version == StateVersion.V1) {
            registry.onPreSessionEnd()
        }
    }

    /**
     * Ends the session part span and starts the next, as the SDK does between [endPart] and [startPart]. Both versions do this,
     * and it resets the count of spans a part may hold, which v1's state spans would otherwise use up.
     */
    fun rollSessionSpan() {
        telemetry.currentSessionPartSpan.endSession(startNewSession = true)
    }

    /**
     * What state capture does as a part starts. v1 starts each state's span for the part; v2 closes the open journal and opens
     * [journal] in one call.
     */
    fun startPart(journal: StateJournal = discardingJournal) {
        when (version) {
            StateVersion.V1 -> registry.onPostSessionChange()
            StateVersion.V2 -> checkNotNull(recorder).switchJournal(journal, clock.now())
        }
    }

    /**
     * Starts a new part with no telemetry left over from the last one.
     */
    fun restartPart(journal: StateJournal = discardingJournal) {
        endPart()
        rollSessionSpan()
        startPart(journal)
    }

    /**
     * Ends the last part: v1 ends each state's span, v2 closes the open journal with no part to follow.
     */
    fun endLastPart() {
        when (version) {
            StateVersion.V1 -> registry.onPreSessionEnd()
            StateVersion.V2 -> checkNotNull(recorder).switchJournal(null, clock.now())
        }
    }

    /**
     * A journal writer for a part's folder, writing on [worker].
     */
    fun newJournalWriter(folder: BenchmarkPartFolder, worker: BackgroundWorker): StateJournalWriter =
        StateJournalWriter(folder.target, worker, errorHandler, NoopTelemetryService)

    /**
     * v1's span for the state at [index] in the part that is open.
     */
    fun stateSpan(index: Int): EmbraceSdkSpan {
        val name = "state-${stateNames[index]}"
        return telemetry.spanRepository.getActiveEmbraceSpans().first { it.name().endsWith(name) }
    }

    /**
     * What every running span would be persisted as, the session part span included.
     */
    fun liveSpanSnapshots(): List<Span> = telemetry.spanRepository.getActiveEmbraceSpans().mapNotNull(EmbraceSdkSpan::snapshot)

    /**
     * Lets go of the spans and logs the benchmark made, which the SDK would otherwise hand to delivery.
     */
    fun discardCompletedTelemetry() {
        telemetry.spanRepository.flushOtelSpans()
        while (telemetry.logSink.flushBatch().isNotEmpty()) {
            // drained in batches
        }
    }

    override fun close() {
        registry.close()
        discardCompletedTelemetry()
    }

    /**
     * What v1 enriches every log with for the states, read as the SDK reads it for each log.
     */
    private fun stateMetadata(): Map<String, String> = mutableMapOf<String, String>().apply {
        registry.getCurrentStates().forEach { put(it.key, it.value.toString()) }
    }

    private object NoopTelemetryService : InternalTelemetryService {
        override fun onPublicApiCalled(name: String) {
        }

        override fun logStorageTelemetry(storageTelemetry: Map<String, String>) {
        }

        override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
        }

        override fun trackSlowCallback(name: String, durationMs: Long) {
        }

        override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
    }

    companion object {
        /**
         * Above what any benchmark reports in one part, so no limit refuses a change being measured.
         */
        const val STATE_LIMIT: Int = 10_000

        const val PROCESS_IDENTIFIER: String = "benchmark-process"

        private val STATE_NAMES = listOf("network", "power", "screen-automatic")
        private val STATE_VALUES = listOf(
            arrayOf("wifi", "none"),
            arrayOf("normal", "low"),
            arrayOf("HomeScreen", "SettingsScreen"),
        )
        private val DEFAULT_VALUES = arrayOf("value-a", "value-b")
    }
}
