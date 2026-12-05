package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.sdk.IdGenerator
import io.embrace.android.embracesdk.internal.otel.spans.DefaultSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.state.AppReceivers
import io.embrace.android.embracesdk.internal.otel.state.LogStamper
import io.embrace.android.embracesdk.internal.otel.state.SpanStateLinker
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshots
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.semconv.AndroidAttributes
import io.opentelemetry.kotlin.semconv.DeviceAttributes
import io.opentelemetry.kotlin.semconv.OsAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import io.opentelemetry.kotlin.semconv.TelemetryAttributes
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

class OtelSdkConfig(
    spanRepository: SpanRepository,
    logSink: LogSink,
    val sdkName: String,
    val sdkVersion: String,
    val appVersion: String,
    val packageName: String,
    private val systemInfo: SystemInfo,
    private val uuidSource: UuidSource,
    private val sessionIdsProvider: () -> SessionIdsProvider? = { null },
    private val userIdProvider: () -> String? = { null },
    private val eventMetadataProvider: () -> Map<String, String> = { emptyMap() },
    private val processIdentifierProvider: () -> String = IdGenerator.Companion::generateLaunchInstanceId,
    private val externalExportDispatcher: ExternalExportDispatcher,
    val externalConfig: ExternalOtelConfig = ExternalOtelConfig(),
    private val clock: Clock,
    stateSnapshotsProvider: () -> StateSnapshots?,
    private val configuredStateRendering: String,
) : AutoCloseable {

    /**
     * Where every state's value is read from, or null where state is not journaled. It is asked for once, when the
     * first thing that needs it is built.
     */
    private val stateSnapshots: StateSnapshots? by lazy(stateSnapshotsProvider)

    private val appReceivers: AppReceivers by lazy { AppReceivers(externalConfig) }

    /**
     * True when at least one log processor or log exporter was registered by the app.
     */
    val appReceivesLogs: Boolean
        get() = appReceivers.receivesLogs

    /**
     * How state is shown to the app's processors and exporters, or null where state is not journaled or the app has
     * none of them.
     */
    val stateRendering: StateRendering? by lazy {
        if (stateSnapshots == null) {
            null
        } else {
            StateRendering.resolve(
                configured = configuredStateRendering,
                receivesLogs = appReceivers.receivesLogs,
                receivesSpans = appReceivers.receivesSpans,
            )
        }
    }

    val resourceAction: AttributesMutator.() -> Unit
        get() = {
            setStringAttribute(ServiceAttributes.SERVICE_NAME, packageName)
            setStringAttribute(ServiceAttributes.SERVICE_VERSION, appVersion)
            setStringAttribute(OsAttributes.OS_NAME, systemInfo.osName)
            setStringAttribute(OsAttributes.OS_VERSION, systemInfo.osVersion)
            setStringAttribute(OsAttributes.OS_TYPE, systemInfo.osType)
            setStringAttribute(OsAttributes.OS_BUILD_ID, systemInfo.osBuild)
            setStringAttribute(AndroidAttributes.ANDROID_OS_API_LEVEL, systemInfo.androidOsApiLevel)
            setStringAttribute(DeviceAttributes.DEVICE_MANUFACTURER, systemInfo.deviceManufacturer)
            setStringAttribute(DeviceAttributes.DEVICE_MODEL_IDENTIFIER, systemInfo.deviceModel)
            setStringAttribute(DeviceAttributes.DEVICE_MODEL_NAME, systemInfo.deviceModel)
            setStringAttribute(TelemetryAttributes.TELEMETRY_DISTRO_NAME, sdkName)
            setStringAttribute(TelemetryAttributes.TELEMETRY_DISTRO_VERSION, sdkVersion)

            externalConfig.getResourceAttributes().forEach {
                setStringAttribute(it.key, it.value)
            }

            // written last, so that an attribute of this name that the app set does not replace it
            if (stateSnapshots != null) {
                setStringAttribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, processIdentifier)
            }
        }

    /**
     * Unique ID generated for an instance of the app process and not related to the actual process ID assigned by the OS.
     * This allows us to explicitly relate all the sessions associated with a particular app launch rather than having the backend figure
     * this out by proximity for stitched sessions.
     */
    val processIdentifier: String by lazy {
        EmbTrace.trace(sectionName = "process-identifier-init", code = processIdentifierProvider)
    }

    /**
     * Links spans to the changes of state, or null where state is not journaled.
     */
    val spanStateLinker: SpanStateLinker? by lazy {
        stateSnapshots?.let { snapshots ->
            SpanStateLinker(
                stateSnapshots = snapshots,
                showsValues = stateRendering == StateRendering.VERBOSE && appReceivers.receivesSpans,
            )
        }
    }

    @Volatile
    private var exportEnabled: Boolean = true
    private val exportCheck: () -> Boolean = { exportEnabled }

    fun disableDataExport() {
        exportEnabled = false
    }

    override fun close() {
        val components = with(externalConfig) {
            getSpanExporters() + getLogExporters() + getSpanProcessors() + getLogRecordProcessors()
        }
        if (components.isNotEmpty()) {
            externalExportDispatcher.dispatch(components) { component ->
                component.shutdown()
            }
        }
        externalExportDispatcher.shutdown()
    }

    private val spanExporter: DefaultSpanExporter by lazy {
        DefaultSpanExporter(
            spanRepository = spanRepository,
            externalExporters = appReceivers.spanExporters.map(::PrivateTelemetryFilteringSpanExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
            stateLinker = spanStateLinker,
        )
    }
    val spanProcessor: SpanProcessor by lazy {
        EmbraceSpanProcessor(
            sessionIdsProvider,
            userIdProvider,
            processIdentifier,
            spanExporter,
        )
    }

    private val logRecordExporter: DefaultLogRecordExporter by lazy {
        DefaultLogRecordExporter(
            logSink = logSink,
            externalExporters = appReceivers.logExporters.map(::PrivateTelemetryFilteringLogRecordExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
        )
    }

    val logRecordProcessor: LogRecordProcessor by lazy {
        EmbraceLogRecordProcessor(
            uuidSource,
            eventMetadataProvider,
            logRecordExporter,
            LogStamper(
                clock = clock,
                stateSnapshots = stateSnapshots,
                stampRecords = appReceivers.receivesLogs,
            ),
        )
    }

    val externalSpanProcessors: List<SpanProcessor> by lazy {
        appReceivers.spanProcessors.map { PrivateTelemetryFilteringSpanProcessor(it, spanStateLinker, exportCheck) }
    }

    val externalLogRecordProcessors: List<LogRecordProcessor> by lazy {
        val guardStateStem = stateSnapshots != null
        appReceivers.logProcessors.map { PrivateTelemetryFilteringLogRecordProcessor(it, guardStateStem, exportCheck) }
    }
}
