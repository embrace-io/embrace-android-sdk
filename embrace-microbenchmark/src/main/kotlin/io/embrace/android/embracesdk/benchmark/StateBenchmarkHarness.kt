package io.embrace.android.embracesdk.benchmark

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationTrackingService
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.arch.store.DeliveredAeiStore
import io.embrace.android.embracesdk.internal.arch.store.NetworkCaptureRuleStore
import io.embrace.android.embracesdk.internal.capture.state.StateRecorder
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParents
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.resurrection.withStateChangeLog
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.QueuedStateJournalSink
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRead
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateJournalSink
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor

/**
 * How the entries of a state journal get from whatever reports a change to the file.
 */
internal enum class JournalWorker {

    /**
     * The worker never runs, so entries queue and nothing is written.
     */
    HELD,

    /**
     * The worker is a thread of its own with nothing else to do.
     */
    FREE,

    /**
     * There is no worker: an entry is written before the report returns.
     */
    INLINE,
}

/**
 * Runs [stateCount] app states through the real data sources, either as the older state model does, with a span for each state,
 * or as the newer one does, with one journal for all of them. Logs, spans and files are the real ones, so that the two models
 * can be measured doing the same work.
 */
internal class StateBenchmarkHarness(
    val stateCount: Int,
    val newerModel: Boolean,
    private val sessionsDir: File,
    journalWorker: JournalWorker = JournalWorker.HELD,
) {
    val clock = SteppedClock()
    private val eventBus: EventBus
    private val recorder: StateRecorder?
    private val telemetry: TelemetryDestinationHarness
    private val registry: InstrumentationRegistryImpl
    private val dataSources: List<BenchmarkStateDataSource>
    private val executor: ScheduledThreadPoolExecutor?
    private val release = CountDownLatch(1)
    private val worker: BackgroundWorker?
    private var partCount = 0
    private var journal: OpenJournal? = null
    private var reports = 0

    val errorHandler: ErrorHandler get() = telemetry.errorHandler

    init {
        lateinit var states: InstrumentationRegistryImpl
        recorder = if (newerModel) {
            // no limit shared by all states, so that every change measured is one the journal lists
            StateRecorder(clock, NoTelemetry, maxChangesInJournal = Int.MAX_VALUE)
        } else {
            null
        }
        telemetry = TelemetryDestinationHarness(
            useKotlinSdk = true,
            clock = clock,
            stateSnapshots = recorder,
            eventMetadataProvider = { states.getCurrentStates().mapValues { it.value.toString() } },
        )
        eventBus = EventBus(telemetry.errorHandler)
        recorder?.let {
            eventBus.addHandler(StateDeclaration.KEY, it::onDeclaration)
            eventBus.addHandler(StateUpdate.KEY, it::onUpdate)
        }
        executor = when (journalWorker) {
            JournalWorker.INLINE -> null
            else -> ScheduledThreadPoolExecutor(1)
        }
        if (journalWorker == JournalWorker.HELD) {
            executor?.submit { release.await() }
        }
        worker = executor?.let(::BackgroundWorker)

        registry = InstrumentationRegistryImpl(telemetry.errorHandler)
        states = registry
        val args = BenchmarkInstrumentationArgs(
            configService = telemetry.configService,
            destination = telemetry.destination,
            errorHandler = telemetry.errorHandler,
            clock = clock,
            telemetryService = NoTelemetry,
            eventBus = eventBus,
        )
        dataSources = List(stateCount) { index -> BenchmarkStateDataSource(args, "bench-state-$index") }
        dataSources.forEach { dataSource -> registry.add { dataSource } }
        changePart()
    }

    /**
     * Reports a change of one state, each state in turn.
     */
    fun reportChange() {
        val index = reports++
        clock.tick()
        dataSources[index % stateCount].onStateChange(VALUES[index % VALUES.size], clock.now())
    }

    /**
     * Emits a single log record through the real pipeline.
     */
    fun log() {
        telemetry.destination.addLog(
            schemaType = SchemaType.Log(TelemetryAttributes()),
            severity = LogSeverity.INFO,
            message = MESSAGE,
        )
    }

    /**
     * Lets go of the logs made so far.
     */
    fun flushLogs() {
        telemetry.logSink.flushBatch()
    }

    /**
     * The attributes of the last log made, as the payload would carry them.
     */
    fun lastLogAttributes(): Map<String, String> =
        telemetry.logSink.logsForNextBatch().last().attributes.orEmpty().associate { it.key.orEmpty() to it.data.orEmpty() }

    /**
     * Ends the session part the states are captured in and begins the next, as far as state capture is concerned.
     */
    fun changePart() {
        clock.tick()
        val directory = SessionPartDirectory(clock.now(), "c2610cd1-389f-422a-bfbc-${partCount.toString().padStart(12, '0')}", USER, PART)
        partCount++
        File(sessionsDir, directory.dirName).mkdirs()
        if (recorder == null) {
            registry.onPreSessionEnd()
            registry.onPostSessionChange()
        } else {
            val opened = OpenJournal(directory)
            recorder.openJournal(opened.sink, clock.now())
            journal = opened
        }
    }

    /**
     * Writes what has changed since the part began to the device again, the way each model keeps a change: the older one
     * rewrites every state's span, and the newer one has already appended each change, so there is nothing more to write.
     */
    fun persistOlderModel(target: SessionPartWriteTarget): Int {
        val snapshots = stateSpans()
        SpanSnapshotsWriter(target, telemetry.errorHandler).write(snapshots)
        return snapshots.size
    }

    /**
     * The spans the older model holds open for the states, as they would be written.
     */
    fun stateSpans(): List<Span> = telemetry.spanRepository.getActiveEmbraceSpans()
        .filter { it.hasEmbraceAttribute(EmbType.State) }
        .mapNotNull { it.snapshot() }

    /**
     * The journal file of the part in progress, where the newer model is on.
     */
    fun currentJournalFile(): File? = journal?.let { fileOf(it.directory, JOURNAL_FILE_NAME) }

    /**
     * Blocks until everything handed to the journal's worker has been written.
     */
    fun awaitJournal() {
        val open = journal ?: return
        while (open.progress.writtenOrdinal < open.sink.handedOver - 1 && !open.progress.stopped) {
            Thread.sleep(1)
        }
    }

    /**
     * A writer that appends to the journal file of [directory], with nothing queued in front of it.
     */
    fun journalWriter(directory: SessionPartDirectory): StateJournalWriter =
        StateJournalWriter(writeTarget(directory), telemetry.errorHandler, StateJournalProgress())

    fun writeTarget(directory: SessionPartDirectory): SessionPartWriteTarget =
        SessionPartWriteTarget(lazy { sessionsDir }, clock) { directory }

    /**
     * A directory for a session part that nothing else in this harness writes to.
     */
    fun newPartDirectory(): SessionPartDirectory {
        val uuid = "e2610cd1-389f-422a-bfbc-${(partCount++).toString().padStart(12, '0')}"
        val directory = SessionPartDirectory(clock.now(), uuid, USER, PART)
        File(sessionsDir, directory.dirName).mkdirs()
        return directory
    }

    fun fileOf(directory: SessionPartDirectory, name: String): File = File(File(sessionsDir, directory.dirName), name)

    /**
     * Leaves a whole session part on the device that holds what the states did in the current part, and returns its directory.
     * The older model's spans are among the part's spans, and the newer model's changes are in its journal.
     */
    fun writePartForDelivery(sessionSpan: Span): SessionPartDirectory {
        // the part ends first, so that its journal is one that was written to the end
        recorder?.closeJournal()
        awaitJournal()
        val directory = SessionPartDirectory(clock.now() + 1, "d2610cd1-389f-422a-bfbc-25312c7a599a", USER, PART)
        File(sessionsDir, directory.dirName).mkdirs()
        val target = writeTarget(directory)
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata() },
            resourceSource = { EnvelopeResource() },
            envelopeVersion = ENVELOPE_VERSION,
            envelopeType = ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = telemetry.errorHandler,
        ).write()
        with(CompletedSpansWriter(target, telemetry.errorHandler)) {
            write(stateSpans() + sessionSpan)
            close()
        }
        journal?.let { open ->
            open.close()
            fileOf(open.directory, JOURNAL_FILE_NAME).copyTo(fileOf(directory, JOURNAL_FILE_NAME))
        }
        return directory
    }

    /**
     * Reads a session part back as the next launch does to deliver it.
     */
    fun readForDelivery(directory: SessionPartDirectory): Envelope<SessionPartPayload> {
        val service = SessionReconstructionService(lazy { sessionsDir }, telemetry.errorHandler)
        val part = checkNotNull(service.reconstruct(directory, newerModel))
        val journalRead = part.stateJournal as? StateJournalRead.Readable ?: return part.envelope
        return part.envelope.withStateChangeLog(journalRead.contents)
    }

    fun close() {
        release.countDown()
        executor?.shutdownNow()
    }

    private inner class OpenJournal(val directory: SessionPartDirectory) {
        val progress = StateJournalProgress()
        private val writer = StateJournalWriter(writeTarget(directory), telemetry.errorHandler, progress)
        val sink = CountingSink(worker?.let { QueuedStateJournalSink(it, writer, progress) }, writer, progress)

        fun close() = writer.close()
    }

    /**
     * Passes entries on to the product's own queue, or straight to the writer where there is no worker, and counts them.
     */
    private class CountingSink(
        private val queued: StateJournalSink?,
        private val writer: StateJournalWriter,
        override val progress: StateJournalProgress,
    ) : StateJournalSink {
        @Volatile
        var handedOver = 0

        override fun append(ordinal: Int, record: StateJournalRecord) {
            handedOver = ordinal + 1
            if (queued == null) {
                writer.write(ordinal, record)
            } else {
                queued.append(ordinal, record)
            }
        }
    }

    companion object {
        const val JOURNAL_FILE_NAME = "state_journal.pb"
        private const val ENVELOPE_VERSION = "0.1.0"
        private const val ENVELOPE_TYPE = "spans"
        private const val USER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val PART = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val MESSAGE = "user reached the checkout screen"

        /**
         * Values made up front, so that making them is never part of what is measured. Neighbours differ, so each is a change.
         */
        private val VALUES = Array(64) { "screen-number-$it" }
    }
}

/**
 * A clock that moves only when told to.
 */
internal class SteppedClock(private var nowMs: Long = 1_700_000_000_000L) : Clock {
    override fun now(): Long = nowMs

    fun tick(ms: Long = 1) {
        nowMs += ms
    }
}

/**
 * A state with nothing particular about it, allowed more changes in a part than any measurement makes.
 */
internal class BenchmarkStateDataSource(args: InstrumentationArgs, name: String) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { BenchmarkState(it, name) },
    defaultValue = "unknown",
    maxTransitions = 1_000_000,
)

internal class BenchmarkState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)

private object NoTelemetry : InternalTelemetryService {
    override fun onPublicApiCalled(name: String) = Unit
    override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit
    override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) = Unit
    override fun trackSlowCallback(name: String, durationMs: Long) = Unit
    override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
}

/**
 * What a state data source needs of the SDK, and nothing else.
 */
private class BenchmarkInstrumentationArgs(
    override val configService: ConfigService,
    override val destination: TelemetryDestination,
    override val errorHandler: ErrorHandler,
    override val clock: Clock,
    override val telemetryService: InternalTelemetryService,
    override val eventBus: EventBus,
) : InstrumentationArgs {
    override val processStartTimeMs: Long = 0L
    override val processIdentifier: String = "benchmark-process"
    override val versionChecker: VersionChecker = BuildVersionChecker
    override val systemInfo: SystemInfo = SystemInfo()
    override val packageInfo: PackageInfo? = null

    override fun sessionPartId(): String = "benchmark-part"
    override fun userSessionId(): String = "benchmark-user-session"
    override fun activeSessionIds(): SessionIdsSnapshot = SessionIdsSnapshot(userSessionId(), sessionPartId())
    override fun userSessionProperties(): Map<String, String> = emptyMap()
    override fun registerSessionPartChangeListener(listener: SessionPartChangeListener) = Unit
    override fun registerSessionPartEndListener(listener: SessionPartEndListener) = Unit
    override fun <T> systemService(name: String): T? = null

    override val processStateTracker: ProcessStateTracker get() = notNeeded()
    override val httpRequestInfoModifierChain: HttpRequestInfoModifierChain get() = notNeeded()
    override val networkSpanParents: NetworkSpanParents get() = notNeeded()
    override val context: Context get() = notNeeded()
    override val application: Application get() = notNeeded()
    override val deliveredAeiStore: DeliveredAeiStore get() = notNeeded()
    override val networkCaptureRuleStore: NetworkCaptureRuleStore get() = notNeeded()
    override val serializer: PlatformSerializer get() = notNeeded()
    override val uuidSource: UuidSource get() = notNeeded()
    override val ordinalStore: OrdinalStore get() = notNeeded()
    override val crashMarkerFile: File get() = notNeeded()
    override val sdkStorage: SdkStorage get() = notNeeded()
    override val navigationTrackingService: NavigationTrackingService get() = notNeeded()
    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = notNeeded()
    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> = notNeeded()

    private fun notNeeded(): Nothing = error("A state data source does not use this")
}
