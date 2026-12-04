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
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.state.StateSnapshotReader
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
    private val clock: Clock = Clock(System::currentTimeMillis),
    private val stateSnapshotReader: StateSnapshotReader? = null,
    private val configuredAppStateRendering: String? = null,
) : AutoCloseable {

    private val stateV2Enabled: Boolean = stateSnapshotReader != null

    /**
     * Captures the app's configured external processors and exporters in one read so the pipeline,
     * the resolved rendering, plain log stamping, and replay agree on which receivers exist.
     */
    private val externalReceivers: ExternalReceiversSnapshot by lazy {
        val spanExporters = externalConfig.getSpanExporters()
        val spanProcessors = externalConfig.getSpanProcessors()
        val logExporters = externalConfig.getLogExporters()
        val logProcessors = externalConfig.getLogRecordProcessors()
        val hasLogReceivers = logExporters.isNotEmpty() || logProcessors.isNotEmpty()
        val hasSpanReceivers = spanExporters.isNotEmpty() || spanProcessors.isNotEmpty()
        val rendering = StateRendering.resolve(
            configured = configuredAppStateRendering,
            hasLogReceivers = hasLogReceivers,
            hasSpanReceivers = hasSpanReceivers,
        )
        ExternalReceiversSnapshot(
            spanExporters = spanExporters,
            spanProcessors = spanProcessors,
            logExporters = logExporters,
            logProcessors = logProcessors,
            hasLogReceivers = hasLogReceivers,
            hasSpanReceivers = hasSpanReceivers,
            rendering = rendering,
        )
    }

    val appStateRendering: StateRendering
        get() = externalReceivers.rendering

    val hasCustomerLogReceivers: Boolean
        get() = externalReceivers.hasLogReceivers

    val shouldTrackVerboseSpanState: Boolean
        get() = stateV2Enabled && externalReceivers.hasSpanReceivers && externalReceivers.rendering == StateRendering.VERBOSE

    val shouldBuildStateReplay: Boolean
        get() = stateV2Enabled && externalReceivers.hasLogReceivers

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
            if (stateV2Enabled) {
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
            externalExporters = externalReceivers.spanExporters.map(::PrivateTelemetryFilteringSpanExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
            verbose = shouldTrackVerboseSpanState,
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
            externalExporters = externalReceivers.logExporters.map(::PrivateTelemetryFilteringLogRecordExporter),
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
            stateSnapshotReader = stateSnapshotReader,
            hasCustomerLogReceivers = externalReceivers.hasLogReceivers,
        )
    }

    val externalSpanProcessors: List<SpanProcessor> by lazy {
        externalReceivers.spanProcessors.map {
            PrivateTelemetryFilteringSpanProcessor(
                delegate = it,
                exportCheck = exportCheck,
                stateV2Enabled = stateV2Enabled,
                verbose = shouldTrackVerboseSpanState,
            )
        }
    }

    val externalLogRecordProcessors: List<LogRecordProcessor> by lazy {
        externalReceivers.logProcessors.map {
            PrivateTelemetryFilteringLogRecordProcessor(
                delegate = it,
                exportCheck = exportCheck,
                stateV2Enabled = stateV2Enabled,
            )
        }
    }

    private class ExternalReceiversSnapshot(
        val spanExporters: List<SpanExporter>,
        val spanProcessors: List<SpanProcessor>,
        val logExporters: List<LogRecordExporter>,
        val logProcessors: List<LogRecordProcessor>,
        val hasLogReceivers: Boolean,
        val hasSpanReceivers: Boolean,
        val rendering: StateRendering,
    )
}
