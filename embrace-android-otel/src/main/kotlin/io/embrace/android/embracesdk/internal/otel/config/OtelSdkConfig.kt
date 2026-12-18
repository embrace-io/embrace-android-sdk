package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.AppAttributeKeysHandoff
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LimitedLogRecordHandoff
import io.embrace.android.embracesdk.internal.otel.logs.LogAttributeLimiter
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.PrivateTelemetryFilteringLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.sdk.IdGenerator
import io.embrace.android.embracesdk.internal.otel.sdk.setTypedAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.internal.otel.spans.DefaultSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.PrivateTelemetryFilteringSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.session.id.SessionIdsProvider
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.UuidSource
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
    private val errorHandler: ErrorHandler,
    private val sessionIdsProvider: () -> SessionIdsProvider? = { null },
    private val userIdProvider: () -> String? = { null },
    private val eventMetadataProvider: () -> Map<String, String> = { emptyMap() },
    private val processIdentifierProvider: () -> String = IdGenerator.Companion::generateLaunchInstanceId,
    private val externalExportDispatcher: ExternalExportDispatcher,
    private val telemetryService: InternalTelemetryService,
    private val bypassLimits: () -> Boolean,
    val externalConfig: ExternalOtelConfig = ExternalOtelConfig(),
    private val limits: OtelLimitsConfig = OtelLimitsConfigImpl,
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

            val attrs = externalConfig.getResourceAttributes().entries
            errorHandler.guardSdkCodeEach(SdkErrorType.OtelResourceAttributeFail, attrs) { (key, value) ->
                setTypedAttribute(key, value.toAttributeValue())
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

    /**
     * Stops telemetry from reaching external exporters and processors, including exports that are queued but haven't started.
     */
    fun disableDataExport() {
        exportEnabled = false
    }

    /**
     * Shuts down the external exporters and processors. A batching processor flushes what it has already buffered when it's
     * shut down, as the OTel specification requires. Not shutting it down wouldn't prevent that export, as it would still
     * happen on the processor's own schedule.
     */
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
            externalExporters = externalConfig.getLogExporters().map(::PrivateTelemetryFilteringLogRecordExporter),
            exportCheck = exportCheck,
            externalExportDispatcher = externalExportDispatcher,
        )
    }

    /**
     * Carries the keys of the app's attributes from the SDK's own logger to the log record processor.
     */
    val appAttributeKeys: AppAttributeKeysHandoff = AppAttributeKeysHandoff()

    // read once: processors may still be added from another thread until the SDK starts
    private val appLogRecordProcessors: List<LogRecordProcessor> by lazy {
        externalConfig.getLogRecordProcessors().toList()
    }

    // with no processor of the app's to show it to, no record needs a view
    private val limitedLogRecords: LimitedLogRecordHandoff? by lazy {
        if (appLogRecordProcessors.isEmpty()) null else LimitedLogRecordHandoff()
    }

    val logRecordProcessor: LogRecordProcessor by lazy {
        EmbraceLogRecordProcessor(
            uuidSource = uuidSource,
            metadataProvider = eventMetadataProvider,
            logRecordExporter = logRecordExporter,
            limiter = LogAttributeLimiter(limits, telemetryService),
            appAttributeKeys = appAttributeKeys,
            sdkLoggerName = sdkName,
            bypassLimits = bypassLimits,
            errorHandler = errorHandler,
            limitedRecords = limitedLogRecords,
        )
    }

    val externalSpanProcessors: List<SpanProcessor> by lazy {
        externalConfig.getSpanProcessors().map { PrivateTelemetryFilteringSpanProcessor(it, exportCheck) }
    }

    val externalLogRecordProcessors: List<LogRecordProcessor> by lazy {
        val processors = appLogRecordProcessors
        val handoff = limitedLogRecords
        if (handoff == null) {
            emptyList()
        } else {
            processors.mapIndexed { index, processor ->
                PrivateTelemetryFilteringLogRecordProcessor(
                    delegate = processor,
                    limitedRecords = handoff,
                    releasesView = index == processors.lastIndex,
                    exportCheck = exportCheck,
                )
            }
        }
    }
}
