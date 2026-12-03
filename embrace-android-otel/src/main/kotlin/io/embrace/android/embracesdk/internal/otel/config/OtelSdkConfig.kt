@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogStateStamp
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.sdk.IdGenerator
import io.embrace.android.embracesdk.internal.otel.spans.DefaultSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.state.StateRendering
import io.embrace.android.embracesdk.internal.otel.state.StateSpanProcessor
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.semconv.AndroidAttributes
import io.opentelemetry.kotlin.semconv.DeviceAttributes
import io.opentelemetry.kotlin.semconv.OsAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import io.opentelemetry.kotlin.semconv.TelemetryAttributes
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

class OtelSdkConfig(
    private val spanRepository: SpanRepository,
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
    private val state: OtelStateConfig? = null,
) : AutoCloseable {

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

            // written after the app's own attributes, so that what a state event names as its process always matches
            if (state != null) {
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

    /**
     * What the app had added when the pipeline was built. Anything it adds later is not served.
     */
    private val receivers: ExternalReceivers by lazy { externalConfig.receivers() }

    /**
     * How state is rendered for the app's own processors and exporters, or null where state is not captured through
     * the recorder or the app added nothing to render for. Fixed once the pipeline is built.
     */
    val stateRendering: StateRendering? by lazy {
        state?.let { StateRendering.of(it.configuredRendering, receivers.receivesLogs, receivers.receivesSpans) }
    }

    /**
     * Whether the app added anything that receives logs, which is what state change events are made for.
     */
    val appReceivesLogs: Boolean get() = receivers.receivesLogs

    private val spanExporter: DefaultSpanExporter by lazy {
        DefaultSpanExporter(
            spanRepository = spanRepository,
            externalExporters = receivers.spanExporters.map(::PrivateTelemetryFilteringSpanExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
            showStateValues = stateRendering == StateRendering.VERBOSE,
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
            clock = clock,
            stateStamp = state?.let { LogStateStamp(it.source, plainForm = receivers.receivesLogs) },
        )
    }

    val externalSpanProcessors: List<SpanProcessor> by lazy {
        val rendering = stateRendering
        receivers.spanProcessors.map { processor ->
            val shown = if (rendering == null) processor else StateSpanProcessor(processor, spanRepository, rendering)
            PrivateTelemetryFilteringSpanProcessor(shown, exportCheck)
        }
    }

    val externalLogRecordProcessors: List<LogRecordProcessor> by lazy {
        receivers.logRecordProcessors.map { PrivateTelemetryFilteringLogRecordProcessor(it, exportCheck) }
    }
}
