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
import io.embrace.android.embracesdk.internal.otel.state.LogStateStamper
import io.embrace.android.embracesdk.internal.otel.state.SpanStateReleaseProcessor
import io.embrace.android.embracesdk.internal.otel.state.SpanStateValues
import io.embrace.android.embracesdk.internal.otel.state.StateAssociation
import io.embrace.android.embracesdk.internal.otel.state.StateRendering
import io.embrace.android.embracesdk.internal.otel.state.StateSpanProcessor
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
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

    /**
     * The SDK clock, used to timestamp the emission of log records.
     */
    private val sdkClock: Clock? = null,

    /**
     * Ties telemetry to app state. Null unless the newer state model is on.
     */
    val stateAssociation: StateAssociation? = null,
) : AutoCloseable {

    private val hasLogReceivers: Boolean by lazy {
        externalConfig.getLogExporters().isNotEmpty() || externalConfig.getLogRecordProcessors().isNotEmpty()
    }

    private val hasSpanReceivers: Boolean by lazy {
        externalConfig.getSpanExporters().isNotEmpty() || externalConfig.getSpanProcessors().isNotEmpty()
    }

    /**
     * How app state is rendered for what the app registered to receive telemetry, or null if the newer state model is off or
     * the app registered nothing. Unless the app asked for one, a receiver of logs gets the events that resolve the numbers
     * on its spans, and an app that only receives spans gets the values on them instead.
     */
    val stateRendering: StateRendering? by lazy {
        val association = stateAssociation
        if (association == null || !(hasLogReceivers || hasSpanReceivers)) {
            null
        } else {
            association.requestedRendering ?: if (hasLogReceivers) StateRendering.ASSOCIATION else StateRendering.VERBOSE
        }
    }

    /**
     * Whether state events are made at all: only an app that receives log records can be handed them.
     */
    val stateEventsWanted: Boolean by lazy { stateAssociation != null && hasLogReceivers }

    private val spanStateValues: SpanStateValues? by lazy {
        val association = stateAssociation
        if (association != null && hasSpanReceivers && stateRendering == StateRendering.VERBOSE) {
            SpanStateValues(association.snapshots)
        } else {
            null
        }
    }

    /**
     * Releases per-span state data when a span is discarded before finishing.
     */
    fun releaseSpanState(spanId: String) {
        spanStateValues?.release(spanId)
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

            if (stateAssociation != null) {
                // what ties a state event to the rest of the process's telemetry. It goes on after whatever the app set, so
                // that an attribute of the same name from the app cannot stand in for it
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
            externalExporters = externalConfig.getSpanExporters().map(::PrivateTelemetryFilteringSpanExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
            stateValues = spanStateValues,
        )
    }
    val spanProcessor: SpanProcessor by lazy {
        EmbraceSpanProcessor(
            sessionIdsProvider,
            userIdProvider,
            processIdentifier,
            spanExporter,
            spanStateValues,
        )
    }

    private val logRecordExporter: DefaultLogRecordExporter by lazy {
        DefaultLogRecordExporter(
            logSink = logSink,
            externalExporters = externalConfig.getLogExporters().map(::PrivateTelemetryFilteringLogRecordExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
        )
    }

    val logRecordProcessor: LogRecordProcessor by lazy {
        EmbraceLogRecordProcessor(
            uuidSource,
            eventMetadataProvider,
            logRecordExporter,
            sdkClock,
            stateAssociation?.let { LogStateStamper(it.snapshots, it.deadProcessStamps, hasLogReceivers) },
        )
    }

    val externalSpanProcessors: List<SpanProcessor> by lazy {
        val association = stateAssociation
        val values = spanStateValues
        val processors = externalConfig.getSpanProcessors().map { processor ->
            val shown = if (association == null) processor else StateSpanProcessor(processor, values)
            PrivateTelemetryFilteringSpanProcessor(shown, exportCheck)
        }
        // what is kept for a span is let go only once everything above has seen the span end
        if (values == null) processors else processors + SpanStateReleaseProcessor(values)
    }

    val externalLogRecordProcessors: List<LogRecordProcessor> by lazy {
        externalConfig.getLogRecordProcessors().map { PrivateTelemetryFilteringLogRecordProcessor(it, exportCheck) }
    }
}
