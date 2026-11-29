@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.destination.TelemetryDestinationImpl
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.config.behavior.BehaviorThresholdCheck
import io.embrace.android.embracesdk.internal.config.behavior.SensitiveKeysBehavior
import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.injection.StateCapture
import io.embrace.android.embracesdk.internal.injection.createCurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.injection.createOtelSdkConfig
import io.embrace.android.embracesdk.internal.injection.createRedactionFunction
import io.embrace.android.embracesdk.internal.injection.createStateCapture
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.impl.EmbClock
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.SpanServiceImpl
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartWriterImpl
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateJournalContents
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * The recording mode under test: one span per state in every session part (what the SDK does with the feature disabled),
 * or a single journal per session part (the feature enabled).
 */
internal enum class StateMode(private val label: String) {
    SPANS("v1"),
    JOURNALED("journaled"),
    ;

    override fun toString(): String = label
}

/**
 * What a run of the fixture is made of.
 *
 * [stateCount] states are declared, named `state-0` and up, each with values of 13 characters. [changeLimit] is how many
 * changes of a state a session part may take: the journal lists that many of a state's changes, and in the mode that makes a
 * span of its own, the data source passes on that many. The SDK's own limit on a span's events still applies in that mode.
 * [rendering] is what the app's receivers are shown, either `association` or `verbose`, or empty for what the SDK picks
 * for what the app receives. [workerHeld] says whether the session persistence worker and the one that builds change events
 * run nothing until the fixture runs them.
 */
internal data class StateFixtureSettings(
    val mode: StateMode,
    val stateCount: Int,
    val changeLimit: Int = DEFAULT_CHANGE_LIMIT,
    val rendering: String = "",
    val appLogExporter: Boolean = false,
    val appSpanExporter: Boolean = false,
    val retainAppTelemetry: Boolean = false,
    val workerHeld: Boolean = true,
    val useKotlinSdk: Boolean = true,
) {
    companion object {
        /**
         * What a state's span takes in the mode that makes one, and what the SDK lists of a state's changes by default.
         */
        const val DEFAULT_CHANGE_LIMIT: Int = 100
    }
}

/**
 * A session part as it reads back for delivery: the envelope, with the journal's span added where state is journaled, and
 * what the journal held.
 */
internal class DeliveredPart(
    val envelope: Envelope<SessionPartPayload>,
    val journal: StateJournalContents?,
    val directory: SessionPartDirectory,
)

/**
 * The real span stack, the real session part writer, and the real reader of a session part, wired as the SDK wires them, with
 * states that are fake data sources in either mode. Nothing is faked but what the SDK takes from the platform: the clock, the
 * ids and the workers, which a benchmark has to be able to hold.
 *
 * It leaves out what a benchmark of state has no use for: the session orchestrator, the periodic cache, payload delivery, and
 * the user and experiment records that the SDK also stamps on a log.
 */
internal class StateCaptureFixture(
    val settings: StateFixtureSettings,
    val sessionsDir: File,
) : AutoCloseable {

    val clock = FixtureClock(START_TIME_MS)
    val errors = RecordingErrorHandler()
    val telemetry = CountingTelemetryService()
    val workers = FixtureWorkers(settings.workerHeld)
    val journaled: Boolean = settings.mode == StateMode.JOURNALED

    val appLogs: RecordingLogExporter? =
        if (settings.appLogExporter) RecordingLogExporter(settings.retainAppTelemetry) else null
    val appSpans: RecordingSpanExporter? =
        if (settings.appSpanExporter) RecordingSpanExporter(settings.retainAppTelemetry) else null

    private val sessionIds = FixtureSessionIds(USER_SESSION_ID, PART_IDS[1])
    private var partCount = 1

    @Volatile
    private var activePartId: String? = null

    private val config = EmbraceConfig(
        appState = { AppStateConfig(enabled = { journaled }, rendering = { settings.rendering }) },
        autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { true }) },
        persistence = { PersistenceConfig(multiFileEnabled = { true }) },
    )

    /**
     * Ids that count up, so that two runs of the same work record the same ids and a compressor sees the same bytes, taken from
     * a list made ahead so that making one allocates nothing. (The ids of spans and traces come from the OpenTelemetry SDK and
     * are random.)
     */
    private val uuidCounter = AtomicLong()
    private val uuidSource = UuidSource { UUIDS[(uuidCounter.incrementAndGet() % UUIDS.size).toInt()] }
    private val configService = BenchmarkConfigService(
        thresholdCheck = BehaviorThresholdCheck { uuidSource.createUuid() },
        remoteConfig = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = if (settings.useKotlinSdk) 100f else 0f)),
        config = config,
    )

    private val externalOtelConfig = ExternalOtelConfig().apply {
        appLogs?.let(::addLogExporter)
        appSpans?.let(::addSpanExporter)
    }

    val spanRepository = SpanRepository(errors)
    val logSink: LogSink = LogSinkImpl(errors)
    private val openTelemetryClock = EmbClock(clock)

    /**
     * What journals state, or null in the mode that makes a span for each state.
     */
    val stateCapture: StateCapture? = createStateCapture(
        configService = configService,
        clock = clock,
        telemetryService = telemetry,
        errorHandler = errors,
        externalOtelConfig = externalOtelConfig,
        workerThreadPool = workers,
        loggerSupplier = { otelSdkWrapper.sdkLogger },
        openTelemetrySupplier = { otelSdkWrapper.openTelemetryKotlin },
        processIdentifierProvider = { PROCESS_IDENTIFIER },
    )

    val recorder: StateRecorder? get() = stateCapture?.recorder

    private val otelSdkWrapper: OtelSdkWrapper by lazy {
        OtelSdkWrapper(
            otelClock = openTelemetryClock,
            configuration = createOtelSdkConfig(
                spanRepository = spanRepository,
                logSink = logSink,
                instrumentedConfig = InstrumentedConfigImpl,
                systemInfo = SystemInfo(),
                uuidSource = uuidSource,
                errorHandler = errors,
                externalOtelConfig = externalOtelConfig,
                sessionIdsProvider = { sessionIds },
                eventMetadataProvider = ::eventMetadata,
                stateAssociation = stateCapture?.association,
            ),
            spanServiceProvider = { spanService },
            errorHandler = errors,
            useKotlinSdk = configService.otelBehavior.shouldUseKotlinSdk(),
        )
    }

    private val dataValidator = DataValidator(
        bypassValidation = configService::isOnlyUsingOtelExporters,
        telemetryService = telemetry,
    )

    val currentSessionPartSpan: CurrentSessionPartSpan = createCurrentSessionPartSpan(
        openTelemetryClock = openTelemetryClock,
        telemetryService = telemetry,
        errorHandler = errors,
        spanRepository = spanRepository,
        tracerSupplier = { otelSdkWrapper.sdkTracer },
        openTelemetrySupplier = { otelSdkWrapper.openTelemetryKotlin },
        embraceSpanFactorySupplier = { embraceSpanFactory },
        uuidSource = uuidSource,
        otelBehaviorSupplier = { configService.otelBehavior },
        customBreadcrumbLimitSupplier = { configService.config.breadcrumb.customLimit },
    )

    private val embraceSpanFactory = EmbraceSpanFactoryImpl(
        openTelemetryClock = openTelemetryClock,
        spanRepository = spanRepository,
        dataValidator = dataValidator,
        stopCallback = currentSessionPartSpan::spanStopCallback,
        redactionFunction = createRedactionFunction(SensitiveKeysBehavior(configService.config.sensitiveKeys)),
        telemetryService = telemetry,
        errorHandler = errors,
        stateAssociation = stateCapture?.association,
    )

    val spanService: SpanService by lazy {
        SpanServiceImpl(
            spanRepository = spanRepository,
            canStartNewSpan = currentSessionPartSpan::canStartNewSpan,
            dataValidator = dataValidator,
            embraceSpanFactory = embraceSpanFactory,
            tracer = otelSdkWrapper.sdkTracer,
            openTelemetry = otelSdkWrapper.openTelemetryKotlin,
        )
    }

    val destination: TelemetryDestination = TelemetryDestinationImpl(
        clock = clock,
        spanService = spanService,
        loggerSupplier = { otelSdkWrapper.sdkLogger },
        currentSessionPartSpan = currentSessionPartSpan,
        observedTimeIsNow = stateCapture != null,
    )

    private val eventBus = EventBus(errors)

    private val args = FixtureInstrumentationArgs(
        configService = configService,
        destination = destination,
        errorHandler = errors,
        clock = clock,
        telemetryService = telemetry,
        eventBus = eventBus,
        processStartTimeMs = START_TIME_MS - PROCESS_AGE_MS,
        sessionPartIdSupplier = { activePartId },
        userSessionIdSupplier = { USER_SESSION_ID },
    )

    val sources: List<FixtureStateDataSource> =
        List(settings.stateCount) { FixtureStateDataSource(args, stateName(it), settings.changeLimit) }

    private val changeCounts = IntArray(settings.stateCount)
    private val logSchema = SchemaType.Log(TelemetryAttributes())

    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource = RESOURCE

        override fun add(key: String, value: String) = Unit

        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    val writer = SessionPartWriterImpl(
        sessionsDir = lazy { sessionsDir },
        worker = BackgroundWorker(workers.persistence),
        configService = configService,
        uuidSource = uuidSource,
        clock = clock,
        errorHandler = errors,
        resourceSource = resourceSource,
        metadataSource = EnvelopeMetadataSource { METADATA },
        currentSessionPartSpan = currentSessionPartSpan,
        inFlightSpanSource = spanRepository::getActiveEmbraceSpans,
        telemetryService = telemetry,
        stateRecorder = stateCapture?.recorder,
        onStateJournalProgress = { stateCapture?.eventEmitter?.onJournalProgress() },
    )

    init {
        stateCapture?.recorder?.listenOn(eventBus)
        spanRepository.addCompletedOtelSpansListener(writer::onSpanCompleted)
        spanRepository.addSpanChangeListener { span -> writer.onSpanSnapshotChanged(span) }
        currentSessionPartSpan.initializeService(0)
    }

    /**
     * Starts every state's capture, which gives each its first value, and then the first session part. The last
     * [deferred] states are left for the caller to start, with [startState], once the part is under way.
     */
    fun start(deferred: Int = 0) {
        sources.take(sources.size - deferred).forEach { it.onDataCaptureEnabled() }
        activePartId = sessionIds.partId()
        startPartOfSources()
        clock.advance()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, sessionIds.partId())
    }

    /**
     * Starts the fixture and then changes the part, so that what is measured is a part that is not the process's first: the
     * states have their first values before the first part opens, and a later part carries no record of changes made before it.
     */
    fun startInLaterPart(deferred: Int = 0) {
        start(deferred)
        changePart()
        drain()
    }

    /**
     * Tells the data sources a part has started, as the SDK does: each one has its limit on changes reset, and then is told.
     */
    private fun startPartOfSources() {
        for (index in sources.indices) {
            sources[index].resetDataCaptureLimits()
            sources[index].onPostSessionChange()
        }
    }

    /**
     * Starts the capture of state [index], which gives it its first value.
     */
    fun startState(index: Int) {
        sources[index].onDataCaptureEnabled()
    }

    /**
     * The id of the session part in progress, or of the last one if none is.
     */
    fun partId(): String = sessionIds.partId()

    /**
     * Reports the next value of state [index], which differs from the one before it. The values come from a list made ahead,
     * so that a report allocates nothing of its own, and a state that changes more times than the list is long repeats them.
     */
    fun change(index: Int) {
        clock.advance()
        val count = ++changeCounts[index]
        sources[index].onStateChange(VALUES[count % VALUES.size], clock.now())
    }

    /**
     * Reports [times] changes of state [index].
     */
    fun change(index: Int, times: Int) {
        repeat(times) { change(index) }
    }

    /**
     * Reports [times] changes of every state, taking the states in turn within each round.
     */
    fun changeAll(times: Int) {
        repeat(times) {
            for (index in sources.indices) {
                change(index)
            }
        }
    }

    /**
     * How many changes of state [index] have been reported since the fixture was made.
     */
    fun changeCount(index: Int): Int = changeCounts[index]

    /**
     * The value state [index] holds now, as the fixture reported it.
     */
    fun currentValue(index: Int): String =
        if (changeCounts[index] == 0) FixtureStateDataSource.INITIAL_VALUE else VALUES[changeCounts[index] % VALUES.size]

    /**
     * Ends the session part in progress and starts the next, in the order the SDK does: the data sources are told the part is
     * ending, the part's span ends and the writer is told, the data sources are told the next part has started, and then the
     * writer is told of the part and that the change of part has settled.
     */
    fun changePart() {
        val ending = sessionIds.partId()
        for (index in sources.indices) {
            sources[index].onPreSessionEnd()
        }
        sessionIds.change(PART_IDS[++partCount % PART_IDS.size])
        currentSessionPartSpan.endSession(startNewSession = true)
        writer.onSessionPartEnded(ending)
        activePartId = sessionIds.partId()
        startPartOfSources()
        clock.advance()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, sessionIds.partId())
        writer.onSessionPartTransitionSettled()
    }

    /**
     * Ends the session part in progress with none to follow it.
     */
    fun endPart() {
        val ending = sessionIds.partId()
        for (index in sources.indices) {
            sources[index].onPreSessionEnd()
        }
        currentSessionPartSpan.endSession(startNewSession = false)
        writer.onSessionPartEnded(ending)
        activePartId = null
        writer.onSessionPartTransitionSettled()
    }

    /**
     * Runs everything the persistence worker and the event worker have been handed, on this thread, until neither has more.
     * Only for a fixture whose workers are held.
     */
    fun drain() {
        do {
            val ran = workers.persistence.runQueued() + workers.events.runQueued()
        } while (ran > 0)
    }

    /**
     * Ends the session part in progress, starts the next, runs what the workers were handed and removes the folders of the
     * parts that are over, so that a run that goes on for long neither piles up work nor fills the disk.
     */
    fun recycle() {
        changePart()
        drain()
        pruneFinishedParts()
    }

    /**
     * Removes the folder of every session part but the one in progress. Only once the workers have written what they were
     * handed.
     */
    fun pruneFinishedParts() {
        val current = sessionIds.partId()
        sessionsDir.listFiles()?.forEach { folder ->
            if (SessionPartDirectory.fromDirName(folder.name)?.sessionPartId != current) {
                folder.deleteRecursively()
            }
        }
    }

    /**
     * The limits the SDK applied during the run, by the kind of telemetry each was applied to, except those in [expected]. A
     * run is only worth measuring if none was applied that it did not mean to reach: a change refused by a limit takes a
     * different, shorter path than one that is taken.
     */
    fun unexpectedLimits(expected: Set<String> = emptySet()): Map<String, Int> =
        telemetry.appliedLimits().filterKeys { it !in expected }

    /**
     * Lets go of the logs stored so far.
     */
    fun discardLogs() {
        logSink.flushBatch()
    }

    /**
     * Where the workers run free, waits until they have nothing to do, running what was delayed first.
     */
    fun settle() {
        workers.persistence.settle()
        workers.events.settle()
        workers.persistence.settle()
    }

    /**
     * Makes a log through the SDK's own path for one, which stamps it with state and stores it.
     */
    fun log(message: String = LOG_MESSAGE) {
        destination.addLog(logSchema, LogSeverity.INFO, message)
    }

    /**
     * Makes an app span, starts it and returns it.
     */
    fun startSpan(name: String = SPAN_NAME): EmbraceSdkSpan =
        spanService.startSpan(name = name, startTimeMs = clock.now(), internal = false)

    /**
     * Reads the session part with id [sessionPartId] the way delivery does, and, where state is journaled, adds the journal's
     * span to it.
     */
    fun read(sessionPartId: String = sessionIds.partId()): DeliveredPart {
        val directory = checkNotNull(sessionsDir.list()).mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == sessionPartId }
        val decoded = checkNotNull(
            SessionReconstructionService(lazy { sessionsDir }, errors).reconstruct(directory, withStateJournal = journaled),
        ) { "the session part could not be read: ${errors.describe()}" }
        val delivery = stateCapture?.journalDelivery
        val journal = delivery?.contentsOf(decoded.stateJournal)
        val envelope = delivery?.withChangeLog(decoded.envelope, journal) ?: decoded.envelope
        return DeliveredPart(envelope, journal, directory)
    }

    /**
     * The folder of the session part with id [sessionPartId].
     */
    fun partFolder(sessionPartId: String = sessionIds.partId()): File {
        val directory = checkNotNull(sessionsDir.list()).mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == sessionPartId }
        return File(sessionsDir, directory.dirName)
    }

    /**
     * Waits until the app's log exporter has been handed [count] records, which it is on a thread of its own.
     */
    fun awaitAppLogs(count: Int) = await("app log exporter to be handed $count records") { (appLogs?.handedCount() ?: 0) >= count }

    /**
     * Waits until the app's span exporter has been handed [count] spans, which it is on a thread of its own.
     */
    fun awaitAppSpans(count: Int) = await("app span exporter to be handed $count spans") { (appSpans?.handedCount() ?: 0) >= count }

    private fun await(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + AWAIT_NANOS
        while (!done()) {
            check(System.nanoTime() < deadline) { "timed out waiting for the $what" }
            Thread.sleep(AWAIT_POLL_MS)
        }
    }

    override fun close() {
        writer.close()
        workers.close()
    }

    /**
     * What the SDK stamps on a log from outside the state capture (the ids of the part, the app's state) and what it asks the
     * data sources for: each active data source's own attributes, which are the ones the mode that makes a span for each state
     * puts on every log.
     */
    private fun eventMetadata(): Map<String, String> = buildMap {
        val ids = sessionIds.getActiveSessionIds()
        put(EmbSessionAttributes.EMB_SESSION_PART_ID, ids.sessionPartId)
        put(EmbSessionAttributes.EMB_USER_SESSION_ID, ids.userSessionId)
        put(EmbSessionAttributes.EMB_STATE, "foreground")
        val states = mutableMapOf<String, Any>()
        sources.filter { it.isActive() }.forEach { states.putAll(it.currentStateAttributes()) }
        states.forEach { put(it.key, it.value.toString()) }
    }

    companion object {
        const val START_TIME_MS: Long = 1_726_739_283_136L
        const val USER_SESSION_ID: String = "4f3c9a7d0b8e5f2a4c116c9b1f2ec1d3"
        const val PROCESS_IDENTIFIER: String = "9d1e7c220f5b4a638c2e6b7d4f1a0e35"
        const val LOG_MESSAGE: String = "a log message of the kind an app writes"
        const val SPAN_NAME: String = "app-work"
        private const val PROCESS_AGE_MS = 60_000L
        private const val AWAIT_NANOS = 20_000_000_000L
        private const val AWAIT_POLL_MS = 2L

        fun stateName(index: Int): String = "state-$index"

        private const val VALUE_POOL_SIZE = 16_384
        private const val ID_POOL_SIZE = 8_192

        /**
         * Values of 13 characters, each different from the one next to it, made once so that reporting one allocates nothing.
         */
        val VALUES: Array<String> = Array(VALUE_POOL_SIZE) { String.format(Locale.ROOT, "value-%07d", it) }

        /**
         * The value a state holds after [count] changes, for a [count] below the length of [VALUES].
         */
        fun valueOf(count: Int): String = VALUES[count % VALUES.size]

        /**
         * Ids of session parts and the ids the SDK asks for, made once.
         */
        private val PART_IDS: Array<String> = Array(ID_POOL_SIZE) { String.format(Locale.ROOT, "%032x", it) }
        private val UUIDS: Array<String> = Array(ID_POOL_SIZE) { String.format(Locale.ROOT, "%032x", it + ID_POOL_SIZE) }

        val RESOURCE: EnvelopeResource = EnvelopeResource(
            appVersion = "3.14.2",
            appFramework = AppFramework.NATIVE,
            buildId = "5b3a1c9e-2f4d-4f7a-9c1b-8d6e0f2a7b41",
            appEcosystemId = "io.embrace.exampleapp",
            buildType = "release",
            buildFlavor = "production",
            environment = "prod",
            bundleVersion = "4821",
            sdkVersion = "8.0.0",
            sdkSimpleVersion = 800,
            deviceManufacturer = "Google",
            deviceModel = "Pixel 8a",
            deviceArchitecture = "arm64-v8a",
            jailbroken = false,
            diskTotalCapacity = 128_000_000_000L,
            osType = "linux",
            osName = "android",
            osVersion = "15",
            osCode = "35",
            screenResolution = "1080x2400",
            numCores = 8,
            deviceSocModel = "Tensor G3",
        )

        val METADATA: EnvelopeMetadata = EnvelopeMetadata(
            userId = "8f14e45fceea167a5a36dedd4bea2543",
            email = "user@example.com",
            username = "example-user",
            personas = setOf("member", "beta"),
            timezoneDescription = "Europe/London",
            locale = "en_GB",
        )
    }
}
