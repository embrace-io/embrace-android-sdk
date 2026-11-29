package io.embrace.android.embracesdk.benchmark

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationTrackingService
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.arch.store.DeliveredAeiStore
import io.embrace.android.embracesdk.internal.arch.store.NetworkCaptureRuleStore
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPool
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParents
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A clock that moves only when the fixture moves it, so that every timestamp a run records is the same from one run to
 * the next.
 */
internal class FixtureClock(startMs: Long) : Clock {

    private val nowMs = AtomicLong(startMs)

    override fun now(): Long = nowMs.get()

    fun advance(ms: Long = 1L) {
        nowMs.addAndGet(ms)
    }
}

/**
 * An error handler that keeps every SDK error it is told of, so that a run can say it had none.
 */
internal class RecordingErrorHandler : ErrorHandler {

    val errors: MutableList<Pair<SdkErrorType, Throwable>> = CopyOnWriteArrayList()

    override fun log(msg: String, throwable: Throwable?, severity: ErrorHandler.Severity) = Unit

    override fun trackSdkError(type: SdkErrorType, throwable: Throwable) {
        if (type != SdkErrorType.Ignored) {
            errors.add(type to throwable)
        }
    }

    override fun drain(sink: io.embrace.android.embracesdk.internal.logging.SdkErrorSink?) = Unit

    override fun flush() = Unit

    override fun resetLimit() = Unit

    override fun close() = Unit

    fun describe(): String = errors.joinToString(separator = "; ") { (type, error) -> "$type: $error" }
}

/**
 * The SDK's own telemetry, counting every limit that was applied by the kind of telemetry it was applied to.
 */
internal class CountingTelemetryService : InternalTelemetryService {

    private val limits = ConcurrentHashMap<String, AtomicInteger>()

    fun appliedLimitCount(telemetryType: String): Int = limits[telemetryType]?.get() ?: 0

    fun appliedLimits(): Map<String, Int> = limits.mapValues { it.value.get() }

    override fun onPublicApiCalled(name: String) = Unit

    override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit

    override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
        limits.getOrPut(telemetryType) { AtomicInteger() }.incrementAndGet()
    }

    override fun trackSlowCallback(name: String, durationMs: Long) = Unit

    override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
}

/**
 * The ids the part being recorded has, which every span and log is stamped with.
 */
internal class FixtureSessionIds(
    private val userSessionId: String,
    initialPartId: String,
) : SessionIdsProvider {

    private val partId = AtomicReference(initialPartId)

    fun partId(): String = partId.get()

    fun change(newPartId: String) {
        partId.set(newPartId)
    }

    override fun getCurrentUserSessionId(): String = userSessionId

    override fun getCurrentSessionPartId(): String = partId.get()

    override fun getActiveSessionIds(): SessionIdsSnapshot = SessionIdsSnapshot(userSessionId, partId.get())
}

/**
 * The executors a run hands work to: the one the session persistence worker is, and the one the state change events are
 * built on.
 */
internal class FixtureWorkers(held: Boolean) : WorkerThreadPool {

    val persistence = HoldableExecutor(held)
    val events = HoldableExecutor(held)

    override val threadBlockageMonitorThread: AtomicReference<Thread> = AtomicReference()

    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = when (worker) {
        Worker.Background.StateEventWorker -> BackgroundWorker(events)
        else -> error("the fixture has no worker for $worker")
    }

    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> = error("the fixture has no priority workers")

    override fun close() {
        persistence.shutdown()
        events.shutdown()
    }

    override fun awaitTermination(timeoutMs: Long): Boolean = true
}

/**
 * An app's own log exporter, which counts what it is handed and keeps the records where asked.
 */
internal class RecordingLogExporter(private val retain: Boolean) : LogRecordExporter {

    private val handed = AtomicInteger()
    val records: MutableList<LogRecordData> = CopyOnWriteArrayList()

    fun handedCount(): Int = handed.get()

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode {
        if (retain) {
            records.addAll(telemetry)
        }
        handed.addAndGet(telemetry.size)
        return OperationResultCode.Success
    }

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * An app's own span exporter, which counts what it is handed and keeps the spans where asked.
 */
internal class RecordingSpanExporter(private val retain: Boolean) : SpanExporter {

    private val handed = AtomicInteger()
    val spans: MutableList<SpanData> = CopyOnWriteArrayList()

    fun handedCount(): Int = handed.get()

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode {
        if (retain) {
            spans.addAll(telemetry)
        }
        handed.addAndGet(telemetry.size)
        return OperationResultCode.Success
    }

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

private class NamedState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)

/**
 * A data source for one state with string values, with a limit on how many changes of it a session part lists in the mode
 * that journals state, and on how many its span takes in the mode that makes a span of its own.
 */
internal class FixtureStateDataSource(
    args: InstrumentationArgs,
    name: String,
    changeLimit: Int,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { NamedState(it, name) },
    defaultValue = INITIAL_VALUE,
    maxTransitions = changeLimit,
) {
    companion object {
        const val INITIAL_VALUE: String = "value-0000000"
    }
}

/**
 * What a data source is given to work with. Only what a state's data source reads is there: the rest says so if read.
 */
internal class FixtureInstrumentationArgs(
    override val configService: ConfigService,
    override val destination: TelemetryDestination,
    override val errorHandler: ErrorHandler,
    override val clock: Clock,
    override val telemetryService: InternalTelemetryService,
    override val eventBus: EventBus,
    override val processStartTimeMs: Long,
    private val sessionPartIdSupplier: () -> String?,
    private val userSessionIdSupplier: () -> String?,
) : InstrumentationArgs {

    override val processIdentifier: String = "bench-process"

    override fun sessionPartId(): String? = sessionPartIdSupplier()

    override fun userSessionId(): String? = userSessionIdSupplier()

    override fun activeSessionIds(): SessionIdsSnapshot =
        SessionIdsSnapshot(userSessionIdSupplier().orEmpty(), sessionPartIdSupplier().orEmpty())

    override fun userSessionProperties(): Map<String, String> = emptyMap()

    override fun registerSessionPartChangeListener(listener: SessionPartChangeListener) = Unit

    override fun registerSessionPartEndListener(listener: SessionPartEndListener) = Unit

    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = unused("backgroundWorker")

    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> = unused("priorityWorker")

    override fun <T> systemService(name: String): T? = null

    override val packageInfo: PackageInfo? = null

    override val processStateTracker: ProcessStateTracker get() = unused("processStateTracker")
    override val versionChecker: VersionChecker get() = unused("versionChecker")
    override val systemInfo: SystemInfo get() = unused("systemInfo")
    override val httpRequestInfoModifierChain: HttpRequestInfoModifierChain get() = unused("httpRequestInfoModifierChain")
    override val networkSpanParents: NetworkSpanParents get() = unused("networkSpanParents")
    override val context: Context get() = unused("context")
    override val application: Application get() = unused("application")
    override val deliveredAeiStore: DeliveredAeiStore get() = unused("deliveredAeiStore")
    override val networkCaptureRuleStore: NetworkCaptureRuleStore get() = unused("networkCaptureRuleStore")
    override val serializer: PlatformSerializer get() = unused("serializer")
    override val uuidSource: UuidSource get() = unused("uuidSource")
    override val ordinalStore: OrdinalStore get() = unused("ordinalStore")
    override val crashMarkerFile: File get() = unused("crashMarkerFile")
    override val sdkStorage: SdkStorage get() = unused("sdkStorage")
    override val navigationTrackingService: NavigationTrackingService get() = unused("navigationTrackingService")

    private fun unused(name: String): Nothing = throw UnsupportedOperationException("$name is not part of the fixture")
}
