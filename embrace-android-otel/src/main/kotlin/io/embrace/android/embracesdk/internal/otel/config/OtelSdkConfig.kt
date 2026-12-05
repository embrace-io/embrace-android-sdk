package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogStamper
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.sdk.IdGenerator
import io.embrace.android.embracesdk.internal.otel.spans.DefaultSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.otel.state.StateSpanLink
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.semconv.AndroidAttributes
import io.opentelemetry.kotlin.semconv.DeviceAttributes
import io.opentelemetry.kotlin.semconv.OsAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import io.opentelemetry.kotlin.semconv.TelemetryAttributes
import io.opentelemetry.kotlin.tracing.export.SpanExporter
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
    private val stateCaptureProvider: () -> OtelStateCapture? = { null },
    private val clock: Clock = Clock { System.currentTimeMillis() },
) : AutoCloseable {

    /**
     * Snapshot of the app's processors and exporters taken when the pipeline is built. Both the pipeline and the rendering choice use
     * this one snapshot so they cannot disagree.
     */
    private val receivers: ExternalReceivers by lazy {
        ExternalReceivers(
            spanExporters = externalConfig.getSpanExporters(),
            logExporters = externalConfig.getLogExporters(),
            spanProcessors = externalConfig.getSpanProcessors(),
            logProcessors = externalConfig.getLogRecordProcessors(),
        )
    }

    /** What state capture v2 gives the pipeline, or null where v2 does not run. Resolved once, as the pipeline is built. */
    private val stateCapture: OtelStateCapture? by lazy(stateCaptureProvider)

    /** How spans are linked to state, or null where state capture v2 does not run. */
    val stateSpanLink: StateSpanLink? by lazy {
        stateCapture?.let { StateSpanLink(it.reader, verbose = it.rendering == StateRendering.VERBOSE) }
    }

    /** True when the app registered any log processor or exporter, which enables replay events and per-state log attributes. */
    val appReceivesLogs: Boolean
        get() = receivers.logExporters.isNotEmpty() || receivers.logProcessors.isNotEmpty()

    /**
     * Resolves the rendering for the app's receivers: [configured] when set; otherwise association if logs are received, verbose if
     * only span receivers exist, and null with no receivers at all.
     */
    fun stateRenderingFor(configured: StateRendering?): StateRendering? = when {
        appReceivesLogs -> configured ?: StateRendering.ASSOCIATION
        receivers.spanExporters.isNotEmpty() || receivers.spanProcessors.isNotEmpty() -> configured ?: StateRendering.VERBOSE
        else -> null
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

            // added last so the app's resource cannot override it
            if (stateCapture != null) {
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
            externalExporters = receivers.spanExporters.map(::PrivateTelemetryFilteringSpanExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
            stateLink = { stateSpanLink },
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
            externalExporters = receivers.logExporters.map(::PrivateTelemetryFilteringLogRecordExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
        )
    }

    val logRecordProcessor: LogRecordProcessor by lazy {
        EmbraceLogRecordProcessor(
            uuidSource = uuidSource,
            metadataProvider = eventMetadataProvider,
            logRecordExporter = logRecordExporter,
            stamper = LogStamper(
                clock = clock,
                stateReader = { stateCapture?.reader },
                plainFormWanted = appReceivesLogs,
            ),
        )
    }

    val externalSpanProcessors: List<SpanProcessor> by lazy {
        receivers.spanProcessors.map { PrivateTelemetryFilteringSpanProcessor(it, { stateSpanLink }, exportCheck) }
    }

    val externalLogRecordProcessors: List<LogRecordProcessor> by lazy {
        receivers.logProcessors.map { PrivateTelemetryFilteringLogRecordProcessor(it, stateCapture != null, exportCheck) }
    }

    private class ExternalReceivers(
        val spanExporters: List<SpanExporter>,
        val logExporters: List<LogRecordExporter>,
        val spanProcessors: List<SpanProcessor>,
        val logProcessors: List<LogRecordProcessor>,
    )
}
