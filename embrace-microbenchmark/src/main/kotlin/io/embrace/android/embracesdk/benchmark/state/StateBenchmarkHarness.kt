package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.benchmark.TelemetryDestinationHarness
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.createStateV2ConfigService
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartWriterImpl
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.internal.utils.UuidSourceImpl
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.util.concurrent.ScheduledExecutorService

/**
 * Runs the SDK's capture of [stateCount] states, in one of its two ways, with the real recorder, journal, spans and log
 * pipeline and none of the rest of the SDK. A session part's files are written on [journalExecutor], so a benchmark
 * decides whether that thread is free to run.
 */
internal class StateBenchmarkHarness(
    val mode: StateCaptureMode,
    val stateCount: Int,
    private val sessionsDir: File,
    private val journalExecutor: ScheduledExecutorService,
) {
    private val clock = FakeClock()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val telemetryService = FakeInternalTelemetryService()
    private val eventBus = EventBus(errorHandler)
    private var partNumber = 0

    private val recorder: StateRecorder? = when (mode) {
        StateCaptureMode.RECORDER -> StateRecorder(clock, telemetryService) { PROCESS }.also { it.listenTo(eventBus) }
        StateCaptureMode.SPAN_PER_STATE -> null
    }

    private val otel = TelemetryDestinationHarness(
        useKotlinSdk = true,
        clock = clock,
        stateSource = recorder,
        eventMetadataProvider = ::spanPerStateStamp,
        capSpans = false,
    )

    private val states: List<BenchmarkStateDataSource> = run {
        val args = StateBenchmarkArgs(
            base = FakeInstrumentationArgs(
                configService = if (recorder == null) FakeConfigService() else createStateV2ConfigService(),
                errorHandler = errorHandler,
                clock = clock,
                telemetryService = telemetryService,
                sessionPartIdSupplier = { PART_PREFIX + partNumber },
                eventBus = eventBus,
            ),
            destination = otel.destination,
        )
        List(stateCount) { BenchmarkStateDataSource(args, STATE_PREFIX + it) }
    }

    // only the recorder's way of capturing states has anything for a part's writer to do
    private val partWriter: SessionPartWriterImpl? = recorder?.let { createPartWriter(it) }

    /**
     * Starts every state's capture and opens the first session part.
     */
    fun start() {
        partWriter?.onSessionPartStarted(clock.now(), USER_SESSION, PART_PREFIX + partNumber)
        states.forEach { it.onDataCaptureEnabled() }
    }

    /**
     * Reports that the state numbered [state] now has [value].
     */
    fun change(state: Int, value: String) {
        states[state % stateCount].onStateChange(value, clock.now())
    }

    /**
     * Ends the session part and starts the next, as far as states have a share in it.
     */
    fun changePart() {
        val writer = partWriter
        if (writer == null) {
            states.forEach { it.onPreSessionEnd() }
            partNumber++
            states.forEach { it.onPostSessionChange() }
        } else {
            writer.onSessionPartEnded(PART_PREFIX + partNumber)
            partNumber++
            writer.onSessionPartStarted(clock.now(), USER_SESSION, PART_PREFIX + partNumber)
            writer.onSessionPartChangeComplete()
        }
    }

    fun log(message: String) {
        otel.destination.addLog(SchemaType.Log(TelemetryAttributes(customAttributes = null)), LogSeverity.INFO, message)
    }

    /**
     * Takes the logs made so far, so that they do not pile up in memory.
     */
    fun takeLogs(): List<Log> = otel.logSink.flushBatch()

    /**
     * The spans of states that have ended since the last call, where each state has a span.
     */
    fun takeEndedStateSpans(): List<Span> =
        otel.spanRepository.flushOtelSpans().filter { it.hasEmbraceAttribute(EmbType.State) }

    /**
     * The spans of states that are in progress, as they would be persisted, where each state has a span.
     */
    fun stateSpanSnapshots(): List<Span> = otel.spanRepository.getActiveEmbraceSpans()
        .filter { it.hasEmbraceAttribute(EmbType.State) }
        .mapNotNull { it.snapshot() }

    /**
     * Waits until everything handed to the thread that writes a part's files has been written.
     */
    fun awaitWrites() {
        journalExecutor.submit {}.get()
    }

    /**
     * The bytes of every state journal written so far.
     */
    fun journalBytes(): Long = sessionsDir.walkTopDown().filter { it.name == JOURNAL_FILE_NAME }.sumOf { it.length() }

    private fun spanPerStateStamp(): Map<String, String> =
        if (recorder == null) {
            buildMap { states.forEach { state -> state.currentStateAttributes().forEach { (key, value) -> put(key, value.toString()) } } }
        } else {
            emptyMap()
        }

    private fun createPartWriter(stateRecorder: StateRecorder) = SessionPartWriterImpl(
        sessionsDir = lazy { sessionsDir },
        worker = BackgroundWorker(journalExecutor),
        configService = createStateV2ConfigService(),
        uuidSource = UuidSourceImpl(),
        clock = clock,
        errorHandler = errorHandler,
        resourceSource = RESOURCE_SOURCE,
        metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "user") },
        currentSessionPartSpan = otel.currentSessionPartSpan,
        inFlightSpanSource = { emptyList() },
        telemetryService = telemetryService,
        stateRecorder = stateRecorder,
    )

    companion object {
        const val STATE_PREFIX: String = "state-"
        const val JOURNAL_FILE_NAME: String = "state_journal.pb"
        private const val PROCESS = "benchmark-process"
        private const val USER_SESSION = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val PART_PREFIX = "part-"

        private val RESOURCE_SOURCE = object : EnvelopeResourceSource {
            override fun getEnvelopeResource() = EnvelopeResource(appVersion = "1.0")
            override fun add(key: String, value: String) = Unit
            override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
        }
    }
}
