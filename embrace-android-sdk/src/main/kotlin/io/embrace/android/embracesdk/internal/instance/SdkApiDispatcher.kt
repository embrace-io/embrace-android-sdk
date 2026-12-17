@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import android.app.Activity
import android.content.Context
import io.embrace.android.embracesdk.LastRunEndState
import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.api.SdkApi
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.experiments.TrackedExperiment
import io.embrace.android.embracesdk.experiments.TrackedFeatureFlag
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.api.delegate.LateBindingOpenTelemetry
import io.embrace.android.embracesdk.internal.api.delegate.OTelConfigImpl
import io.embrace.android.embracesdk.internal.api.delegate.TrackedExperimentImpl
import io.embrace.android.embracesdk.internal.api.delegate.TrackedFeatureFlagImpl
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logging.guardUserCode
import io.embrace.android.embracesdk.internal.network.parent.NoopNetworkSpanParentToken
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.logs.LogDsl
import io.embrace.android.embracesdk.network.EmbraceNetworkRequest
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.NetworkSpanParentProvider
import io.embrace.android.embracesdk.network.NetworkSpanParentToken
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.network.http.HttpRequestInfoModifier
import io.embrace.android.embracesdk.session.UserSessionEventListener
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanDsl
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.opentelemetry.kotlin.NoopOpenTelemetry
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

/**
 * An [SdkApi] implementation that forwards every call to [target], except [start] and [disable], which call [onStart]
 * and [onDisable]. [target] is volatile and read fresh on every call; it must only ever be changed by
 * [SdkStateHolder]. Setting [target] also points [EmbraceInternalApi] at it, so hosted SDKs always reach the current
 * instance's internal interface.
 */
internal class SdkApiDispatcher(
    initialTarget: SdkInstance,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    otelConfig: ExternalOtelConfig,
    private val onStart: (Context, (SdkConfig.() -> Unit)?) -> Unit,
    private val onDisable: () -> Unit,
) : SdkApi {

    @Volatile
    var target: SdkInstance = initialTarget
        set(value) {
            field = value
            EmbraceInternalApi.delegate = value.internalInterface
        }

    init {
        EmbraceInternalApi.delegate = initialTarget.internalInterface
    }

    private val preStartOtelConfig =
        OTelConfigImpl(otelConfig, errorHandler, "OTel must be configured before Embrace.start() is called")

    private val openTelemetryKotlin = LateBindingOpenTelemetry {
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, NoopOpenTelemetry) { target.getOpenTelemetry() }
    }

    // Not counted: every process that sends a session has made exactly one start call, so the count says nothing.
    override fun start(context: Context, config: (SdkConfig.() -> Unit)?) =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) {
            preStartOtelConfig.close()
            onStart(context, config)
        }

    override fun logMessage(
        message: String,
        severity: Severity,
        attributes: Map<String, Any>,
        action: (LogDsl.() -> Unit)?,
    ) = record("log_message") {
        target.logMessage(message, severity, attributes, action?.let { guardUserAction(it) })
    }

    @Deprecated("Log attachments are deprecated and will be removed in a future release.")
    override fun logMessage(message: String, severity: Severity, properties: Map<String, Any>, attachment: ByteArray) =
        record("log_message") { target.logMessage(message, severity, properties, attachment) }

    @Deprecated("Log attachments are deprecated and will be removed in a future release.")
    override fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any>,
        attachmentId: String,
        attachmentUrl: String,
    ) = record("log_message") { target.logMessage(message, severity, properties, attachmentId, attachmentUrl) }

    @Deprecated("Use logMessage(message, severity, properties) { setException(throwable) } instead.")
    override fun logException(
        throwable: Throwable,
        severity: Severity,
        properties: Map<String, Any>,
        message: String?,
    ) = record("log_message") { target.logException(throwable, severity, properties, message) }

    override fun recordNetworkRequest(
        url: String,
        httpMethod: HttpMethod,
        startTimeMs: Long,
        endTimeMs: Long,
        action: NetworkRequestDsl.() -> Unit,
    ) = record("record_network_request") {
        target.recordNetworkRequest(url, httpMethod, startTimeMs, endTimeMs, guardUserAction(action))
    }

    @Deprecated("Use recordNetworkRequest(url, httpMethod, startTimeMs, endTimeMs) instead.")
    override fun recordNetworkRequest(networkRequest: EmbraceNetworkRequest) =
        record("record_network_request") { target.recordNetworkRequest(networkRequest) }

    override fun addHttpRequestInfoModifier(modifier: HttpRequestInfoModifier) =
        record("add_http_request_info_modifier") { target.addHttpRequestInfoModifier(modifier) }

    override fun removeHttpRequestInfoModifier(modifier: HttpRequestInfoModifier) =
        record("remove_http_request_info_modifier") { target.removeHttpRequestInfoModifier(modifier) }

    override fun setNetworkSpanParent(spanContext: SpanContext): NetworkSpanParentToken =
        record("set_network_span_parent", NoopNetworkSpanParentToken) { target.setNetworkSpanParent(spanContext) }

    override fun clearNetworkSpanParent(token: NetworkSpanParentToken) =
        record("clear_network_span_parent", false) { target.clearNetworkSpanParent(token) }

    override fun clearNetworkSpanParent() =
        record("clear_network_span_parent") { target.clearNetworkSpanParent() }

    override fun setNetworkSpanParentProvider(provider: NetworkSpanParentProvider) =
        record("set_network_span_parent_provider") { target.setNetworkSpanParentProvider(provider) }

    override fun addUserSessionProperty(key: String, value: String, scope: PropertyScope): Boolean =
        record("add_session_property", false) { target.addUserSessionProperty(key, value, scope) }

    override fun removeUserSessionProperty(key: String): Boolean =
        record("remove_session_property", false) { target.removeUserSessionProperty(key) }

    override fun endUserSession() = record("end_session") { target.endUserSession() }

    @Deprecated("Register in Embrace.start(context) { userSession { addListener(listener) } } instead.")
    override fun addUserSessionListener(listener: UserSessionListener) =
        record("add_user_session_listener") { target.addUserSessionListener(listener) }

    override fun removeUserSessionEventListener(listener: UserSessionEventListener) =
        record("remove_user_session_event_listener") { target.removeUserSessionEventListener(listener) }

    @Deprecated("Use removeUserSessionEventListener() with a UserSessionEventListener instead.")
    override fun removeUserSessionListener(listener: UserSessionListener) =
        record("remove_user_session_listener") { target.removeUserSessionListener(listener) }

    override var userIdentifier: String?
        get() = record("get_user_identifier", null) { target.userIdentifier }
        set(value) = record("set_user_identifier") { target.userIdentifier = value }

    @Deprecated("Use startSpan() instead.", ReplaceWith("startSpan(name, parent, autoTerminationMode = autoTerminationMode)"))
    override fun createSpan(
        name: String,
        parent: SpanContext?,
        autoTerminationMode: AutoTerminationMode,
    ): EmbraceSpan =
        record("create_span", NoopEmbraceSdkSpan) {
            target.createSpan(
                name,
                parent,
                autoTerminationMode,
            )
        }

    override fun startSpan(
        name: String,
        parent: SpanContext?,
        startTimeMs: Long?,
        autoTerminationMode: AutoTerminationMode,
        configure: (SpanStartDsl.() -> Unit)?,
    ): EmbraceSpan = record("start_span", NoopEmbraceSdkSpan) {
        target.startSpan(name, parent, startTimeMs, autoTerminationMode, configure)
    }

    override fun <T> recordSpan(
        name: String,
        parent: SpanContext?,
        autoTerminationMode: AutoTerminationMode,
        configure: (SpanStartDsl.() -> Unit)?,
        code: (EmbraceSpan) -> T,
    ): T {
        var userCodeReturned = false
        var userCodeResult: T? = null
        var userCodeError: Throwable? = null
        return try {
            // Can't use record() around recordSpan() - user exceptions will be swallowed by record's guard
            telemetryService.onPublicApiCalled("record_span")
            target.recordSpan(name, parent, autoTerminationMode, configure) { span ->
                try {
                    code(span).also {
                        userCodeResult = it
                        userCodeReturned = true
                    }
                } catch (exc: Throwable) {
                    userCodeError = exc
                    throw exc
                }
            }
        } catch (exc: Throwable) {
            if (exc !== userCodeError) {
                errorHandler.trackSdkError(SdkErrorType.PublicApiFail, exc)
            }
            userCodeError?.let { throw it }
            // run user code if it hasn't run already
            @Suppress("UNCHECKED_CAST")
            if (userCodeReturned) userCodeResult as T else code(NoopEmbraceSdkSpan)
        }
    }

    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        parent: SpanContext?,
        action: (SpanDsl.() -> Unit)?,
    ): Boolean = record("record_completed_span", false) {
        target.recordCompletedSpan(name, startTimeMs, endTimeMs, errorCode, parent, action?.let(::guardUserAction))
    }

    /**
     * Wraps an app-supplied DSL action so a throw from it is logged as app code and stops inside the action. The call
     * then goes on, so the span, log or network request is recorded with what the action set before it threw (a network
     * request only if `completed` or `incomplete` had already run).
     */
    private fun <R> guardUserAction(action: R.() -> Unit): R.() -> Unit = {
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { errorHandler.guardUserCode { action() } }
    }

    @Deprecated(
        "Retain the EmbraceSpan returned when starting a span, or use a SpanProcessor instead. " +
            "If neither fits your use-case, please contact Embrace with feedback.",
    )
    override fun getSpan(spanId: String): EmbraceSpan? =
        record("get_span", null) { target.getSpan(spanId) }

    override fun startView(name: String): Boolean = record("start_view", false) { target.startView(name) }

    override fun endView(name: String): Boolean = record("end_view", false) { target.endView(name) }

    // Invocation not counted because data won't be sent after this call
    override fun disable() = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { onDisable() }

    override fun applicationInitStart() = record("application_init_start") { target.applicationInitStart() }

    override fun applicationInitEnd() = record("application_init_end") { target.applicationInitEnd() }

    // Invocation not counted because it is used internally
    override val isStarted: Boolean get() = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, false) {
        target.isStarted
    }

    override val deviceId: String get() = record("get_device_id", "") { target.deviceId }

    override val currentUserSessionId: String? get() =
        record("get_current_session_id", null) { target.currentUserSessionId }

    override val lastRunEndState: LastRunEndState get() =
        record("get_last_run_end_state", LastRunEndState.Invalid) { target.lastRunEndState }

    override fun getOpenTelemetry(): OpenTelemetry =
        record("get_opentelemetry", openTelemetryKotlin) { openTelemetryKotlin }

    @Deprecated("Configure in Embrace.start(context) { otel { addSpanExporter(...) } } instead.")
    override fun addSpanExporter(spanExporter: SpanExporter) =
        record("add_span_exporter") { preStartOtelConfig.addSpanExporter(spanExporter) }

    @Deprecated("Configure in Embrace.start(context) { otel { addSpanProcessor(...) } } instead.")
    override fun addSpanProcessor(spanProcessor: SpanProcessor) =
        record("add_span_processor") { preStartOtelConfig.addSpanProcessor(spanProcessor) }

    @Deprecated("Configure in Embrace.start(context) { otel { addLogRecordExporter(...) } } instead.")
    override fun addLogRecordExporter(logRecordExporter: LogRecordExporter) =
        record("add_log_record_exporter") { preStartOtelConfig.addLogRecordExporter(logRecordExporter) }

    @Deprecated("Configure in Embrace.start(context) { otel { addLogRecordProcessor(...) } } instead.")
    override fun addLogRecordProcessor(logRecordProcessor: LogRecordProcessor) =
        record("add_log_record_processor") { preStartOtelConfig.addLogRecordProcessor(logRecordProcessor) }

    @Deprecated("Configure in Embrace.start(context) { otel { setResourceAttribute(...) } } instead.")
    override fun setResourceAttribute(key: String, value: String) =
        record("set_resource_attribute") { preStartOtelConfig.setResourceAttribute(key, value) }

    override fun addBreadcrumb(message: String) = record("add_breadcrumb") { target.addBreadcrumb(message) }

    override fun appReady() = record("app_ready") { target.appReady() }

    override fun activityLoaded(activity: Activity) = record("activity_fully_loaded") { target.activityLoaded(activity) }

    // Invocation not counted because it is used internally
    override fun getSdkCurrentTimeMs(): Long =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, System.currentTimeMillis()) { target.getSdkCurrentTimeMs() }

    override fun addLoadTraceAttribute(activity: Activity, key: String, value: Any) =
        record("add_load_trace_attribute") { target.addLoadTraceAttribute(activity, key, value) }

    override fun addLoadTraceChildSpan(
        activity: Activity,
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        action: (SpanDsl.() -> Unit)?,
    ) = record("add_load_trace_child_span") {
        target.addLoadTraceChildSpan(activity, name, startTimeMs, endTimeMs, errorCode, action?.let(::guardUserAction))
    }

    override fun addStartupTraceAttribute(key: String, value: Any) =
        record("add_startup_trace_attribute") { target.addStartupTraceAttribute(key, value) }

    override fun addStartupTraceChildSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        action: (SpanDsl.() -> Unit)?,
    ) = record("add_startup_trace_child_span") {
        target.addStartupTraceChildSpan(name, startTimeMs, endTimeMs, errorCode, action?.let(::guardUserAction))
    }

    override fun observeNavigation(activity: Activity, navigationController: Any) =
        record("observe_navigation") { target.observeNavigation(activity, navigationController) }

    override fun createExperiment(id: String, variant: String?, startedAtMs: Long?): TrackedExperiment =
        record("create_experiment", TrackedExperimentImpl(id, variant, startedAtMs)) {
            target.createExperiment(id, variant, startedAtMs)
        }

    override fun trackExperiment(id: String, variant: String?, startedAtMs: Long?) =
        record("track_experiment") { target.trackExperiment(id, variant, startedAtMs) }

    override fun trackExperiments(experiments: List<TrackedExperiment>) =
        record("track_experiment") { target.trackExperiments(experiments) }

    override fun untrackExperiment(id: String, endedAtMs: Long?) =
        record("untrack_experiment") { target.untrackExperiment(id, endedAtMs) }

    override fun untrackExperiments(ids: List<String>, endedAtMs: Long?) =
        record("untrack_experiment") { target.untrackExperiments(ids, endedAtMs) }

    override fun createFeatureFlag(id: String, variant: String?, startedAtMs: Long?): TrackedFeatureFlag =
        record("create_feature_flag", TrackedFeatureFlagImpl(id, variant, startedAtMs)) {
            target.createFeatureFlag(id, variant, startedAtMs)
        }

    override fun trackFeatureFlag(id: String, variant: String?, startedAtMs: Long?) =
        record("track_feature_flag") { target.trackFeatureFlag(id, variant, startedAtMs) }

    override fun trackFeatureFlags(flags: List<TrackedFeatureFlag>) =
        record("track_feature_flag") { target.trackFeatureFlags(flags) }

    override fun untrackFeatureFlag(id: String, endedAtMs: Long?) =
        record("untrack_feature_flag") { target.untrackFeatureFlag(id, endedAtMs) }

    override fun untrackFeatureFlags(ids: List<String>, endedAtMs: Long?) =
        record("untrack_feature_flag") { target.untrackFeatureFlags(ids, endedAtMs) }

    /**
     * Records usage of the public API [name] then performs [call], returning [fallback] if the SDK throws.
     */
    private fun <T> record(
        name: String,
        fallback: T,
        call: () -> T,
    ): T = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, fallback) {
        telemetryService.onPublicApiCalled(name)
        call()
    }

    private fun record(name: String, call: () -> Unit) = record(name, Unit, call)
}
