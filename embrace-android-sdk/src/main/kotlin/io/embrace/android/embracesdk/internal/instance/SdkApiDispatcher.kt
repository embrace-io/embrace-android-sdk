@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import android.app.Activity
import android.content.Context
import io.embrace.android.embracesdk.LastRunEndState
import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.experiments.TrackedExperiment
import io.embrace.android.embracesdk.experiments.TrackedFeatureFlag
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.api.SdkApi
import io.embrace.android.embracesdk.internal.api.delegate.LateBindingOpenTelemetry
import io.embrace.android.embracesdk.internal.api.delegate.TrackedExperimentImpl
import io.embrace.android.embracesdk.internal.api.delegate.TrackedFeatureFlagImpl
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.network.parent.NoopNetworkSpanParentToken
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.NetworkSpanParentProvider
import io.embrace.android.embracesdk.network.NetworkSpanParentToken
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.network.http.HttpRequestInfoModifier
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanStartAction
import io.opentelemetry.kotlin.NoopOpenTelemetry
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

/**
 * An [SdkApi] implementation that forwards every call to [target], except [start] and [disable], which call [onStart]
 * and [onDisable]. [target] is volatile and read fresh on every call; it must only ever be changed by
 * [SdkStateHolder]. Setting [target] also points [EmbraceInternalApi] at it, so hosted SDKs always reach the current
 * instance's internal interfaces.
 */
internal class SdkApiDispatcher(
    initialTarget: SdkInstance,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val onStart: (Context) -> Unit,
    private val onDisable: () -> Unit,
) : SdkApi {

    @Volatile
    var target: SdkInstance = initialTarget
        set(value) {
            field = value
            EmbraceInternalApi.internalInterfaceApi = value
        }

    init {
        EmbraceInternalApi.internalInterfaceApi = initialTarget
    }

    private val openTelemetryKotlin = LateBindingOpenTelemetry {
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, NoopOpenTelemetry) { target.getOpenTelemetryKotlin() }
    }

    override fun start(context: Context) = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { onStart(context) }

    override fun logMessage(message: String, severity: Severity, properties: Map<String, Any>) =
        record("log_message") { target.logMessage(message, severity, properties) }

    override fun logMessage(message: String, severity: Severity, properties: Map<String, Any>, attachment: ByteArray) =
        record("log_message") { target.logMessage(message, severity, properties, attachment) }

    override fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any>,
        attachmentId: String,
        attachmentUrl: String,
    ) = record("log_message") { target.logMessage(message, severity, properties, attachmentId, attachmentUrl) }

    override fun logInfo(message: String) = record("log_message") { target.logInfo(message) }

    override fun logWarning(message: String) = record("log_message") { target.logWarning(message) }

    override fun logError(message: String) = record("log_message") { target.logError(message) }

    override fun logException(throwable: Throwable, severity: Severity, properties: Map<String, Any>, message: String?) =
        record("log_message") { target.logException(throwable, severity, properties, message) }

    override fun logCustomStacktrace(
        stacktraceElements: Array<StackTraceElement>,
        severity: Severity,
        properties: Map<String, Any>,
        message: String?,
    ) = record("log_message") { target.logCustomStacktrace(stacktraceElements, severity, properties, message) }

    @Deprecated("This API is deprecated and will be removed in a future release.Use logMessage() instead.")
    override fun logPushNotification(
        title: String?,
        body: String?,
        topic: String?,
        id: String?,
        notificationPriority: Int?,
        messageDeliveredPriority: Int?,
        isNotification: Boolean?,
        hasData: Boolean?,
    ) = record("log_push_notification") {
        target.logPushNotification(
            title,
            body,
            topic,
            id,
            notificationPriority,
            messageDeliveredPriority,
            isNotification,
            hasData,
        )
    }

    override fun recordNetworkRequest(
        url: String,
        httpMethod: HttpMethod,
        startTime: Long,
        endTime: Long,
        action: NetworkRequestDsl.() -> Unit,
    ) = record("record_network_request") { target.recordNetworkRequest(url, httpMethod, startTime, endTime, action) }

    override fun addHttpRequestInfoModifier(modifier: HttpRequestInfoModifier) =
        record("add_http_request_info_modifier") { target.addHttpRequestInfoModifier(modifier) }

    override fun removeHttpRequestInfoModifier(modifier: HttpRequestInfoModifier) =
        record("remove_http_request_info_modifier") { target.removeHttpRequestInfoModifier(modifier) }

    override fun setNetworkSpanParent(span: EmbraceSpan): NetworkSpanParentToken =
        record("set_network_span_parent", NoopNetworkSpanParentToken) { target.setNetworkSpanParent(span) }

    override fun setNetworkSpanParent(spanContext: SpanContext): NetworkSpanParentToken =
        record("set_network_span_parent", NoopNetworkSpanParentToken) { target.setNetworkSpanParent(spanContext) }

    override fun clearNetworkSpanParent(token: NetworkSpanParentToken) =
        record("clear_network_span_parent", false) { target.clearNetworkSpanParent(token) }

    override fun clearNetworkSpanParent() =
        record("clear_network_span_parent") { target.clearNetworkSpanParent() }

    override fun setNetworkSpanParentProvider(provider: NetworkSpanParentProvider) =
        record("set_network_span_parent_provider") { target.setNetworkSpanParentProvider(provider) }

    @Deprecated("This is no longer supported")
    override fun generateW3cTraceparent(): String? =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, null) { target.generateW3cTraceparent() }

    override fun addUserSessionProperty(key: String, value: String, scope: PropertyScope): Boolean =
        record("add_session_property", false) { target.addUserSessionProperty(key, value, scope) }

    override fun removeUserSessionProperty(key: String): Boolean =
        record("remove_session_property", false) { target.removeUserSessionProperty(key) }

    override fun endUserSession() = record("end_session") { target.endUserSession() }

    override fun addUserSessionListener(listener: UserSessionListener) =
        record("add_user_session_listener") { target.addUserSessionListener(listener) }

    override fun removeUserSessionListener(listener: UserSessionListener) =
        record("remove_user_session_listener") { target.removeUserSessionListener(listener) }

    override fun setUserIdentifier(userId: String?) = record("set_user_identifier") { target.setUserIdentifier(userId) }

    override fun clearUserIdentifier() = record("clear_user_identifier") { target.clearUserIdentifier() }

    @Deprecated("Use discouraged. Personal identifying information shouldn't be stored in telemetry.")
    override fun setUserEmail(email: String?) = record("set_user_email") { target.setUserEmail(email) }

    @Deprecated("Use discouraged. Personal identifying information shouldn't be stored in telemetry.")
    override fun clearUserEmail() = record("clear_user_email") { target.clearUserEmail() }

    override fun addUserPersona(persona: String) = record("add_user_persona") { target.addUserPersona(persona) }

    override fun clearUserPersona(persona: String) = record("clear_user_persona") { target.clearUserPersona(persona) }

    override fun clearAllUserPersonas() = record("clear_user_personas") { target.clearAllUserPersonas() }

    @Deprecated("Use discouraged. Personal identifying information shouldn't be stored in telemetry.")
    override fun setUsername(username: String?) = record("set_username") { target.setUsername(username) }

    @Deprecated("Use discouraged. Personal identifying information shouldn't be stored in telemetry.")
    override fun clearUsername() = record("clear_username") { target.clearUsername() }

    override fun createSpan(name: String, parent: EmbraceSpan?, autoTerminationMode: AutoTerminationMode): EmbraceSpan =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, NoopEmbraceSdkSpan) {
            target.createSpan(
                name,
                parent,
                autoTerminationMode,
            )
        }

    override fun startSpan(
        name: String,
        parent: EmbraceSpan?,
        startTimeMs: Long?,
        autoTerminationMode: AutoTerminationMode,
    ): EmbraceSpan = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, NoopEmbraceSdkSpan) {
        target.startSpan(
            name,
            parent,
            startTimeMs,
            autoTerminationMode,
        )
    }

    override fun startSpan(
        name: String,
        parent: EmbraceSpan?,
        startTimeMs: Long?,
        autoTerminationMode: AutoTerminationMode,
        action: SpanStartAction.() -> Unit,
    ): EmbraceSpan = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, NoopEmbraceSdkSpan) {
        target.startSpan(name, parent, startTimeMs, autoTerminationMode, action)
    }

    override fun <T> recordSpan(
        name: String,
        parent: EmbraceSpan?,
        attributes: Map<String, String>,
        events: List<EmbraceSpanEvent>,
        autoTerminationMode: AutoTerminationMode,
        code: () -> T,
    ): T {
        var userCodeReturned = false
        var userCodeResult: T? = null
        var userCodeError: Throwable? = null
        return try {
            target.recordSpan(name, parent, attributes, events, autoTerminationMode) {
                try {
                    code().also {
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
            if (userCodeReturned) userCodeResult as T else code()
        }
    }

    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        parent: EmbraceSpan?,
        attributes: Map<String, String>,
        events: List<EmbraceSpanEvent>,
    ): Boolean = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, false) {
        target.recordCompletedSpan(name, startTimeMs, endTimeMs, errorCode, parent, attributes, events)
    }

    override fun getSpan(spanId: String): EmbraceSpan? =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, null) { target.getSpan(spanId) }

    override fun startView(name: String): Boolean = record("start_view", false) { target.startView(name) }

    override fun endView(name: String): Boolean = record("end_view", false) { target.endView(name) }

    override fun disable() = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { onDisable() }

    override fun applicationInitStart() = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) {
        target.applicationInitStart()
    }

    override fun applicationInitEnd() = record("application_init_end") { target.applicationInitEnd() }

    override val isStarted: Boolean get() = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, false) {
        target.isStarted
    }

    override val deviceId: String get() = record("get_device_id", "") { target.deviceId }

    override val currentUserSessionId: String? get() =
        record("get_current_session_id", null) { target.currentUserSessionId }

    override val lastRunEndState: LastRunEndState get() = errorHandler.guardSdkCode(
        SdkErrorType.PublicApiFail,
        LastRunEndState.INVALID,
    ) { target.lastRunEndState }

    override fun addLogRecordExporter(logRecordExporter: LogRecordExporter) =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { target.addLogRecordExporter(logRecordExporter) }

    override fun addSpanExporter(spanExporter: SpanExporter) =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { target.addSpanExporter(spanExporter) }

    override fun addSpanProcessor(spanProcessor: SpanProcessor) =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { target.addSpanProcessor(spanProcessor) }

    override fun addLogRecordProcessor(logRecordProcessor: LogRecordProcessor) =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { target.addLogRecordProcessor(logRecordProcessor) }

    override fun getOpenTelemetryKotlin(): OpenTelemetry = openTelemetryKotlin

    override fun setResourceAttribute(key: String, value: String) =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { target.setResourceAttribute(key, value) }

    override fun addBreadcrumb(message: String) = record("add_breadcrumb") { target.addBreadcrumb(message) }

    override fun appReady() = record("app_ready") { target.appReady() }

    override fun activityLoaded(activity: Activity) = record("activity_fully_loaded") { target.activityLoaded(activity) }

    override fun getSdkCurrentTimeMs(): Long =
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, System.currentTimeMillis()) { target.getSdkCurrentTimeMs() }

    override fun addLoadTraceAttribute(activity: Activity, key: String, value: String) =
        record("add_load_trace_attribute") { target.addLoadTraceAttribute(activity, key, value) }

    override fun addLoadTraceChildSpan(activity: Activity, name: String, startTimeMs: Long, endTimeMs: Long) =
        record("add_load_trace_child_span") { target.addLoadTraceChildSpan(activity, name, startTimeMs, endTimeMs) }

    override fun addLoadTraceChildSpan(
        activity: Activity,
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        attributes: Map<String, String>,
        events: List<EmbraceSpanEvent>,
        errorCode: ErrorCode?,
    ) = record("add_load_trace_child_span") {
        target.addLoadTraceChildSpan(activity, name, startTimeMs, endTimeMs, attributes, events, errorCode)
    }

    override fun addStartupTraceAttribute(key: String, value: String) =
        record("add_startup_trace_attribute") { target.addStartupTraceAttribute(key, value) }

    override fun addStartupTraceChildSpan(name: String, startTimeMs: Long, endTimeMs: Long) =
        record("add_startup_trace_child_span") { target.addStartupTraceChildSpan(name, startTimeMs, endTimeMs) }

    override fun addStartupTraceChildSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        attributes: Map<String, String>,
        events: List<EmbraceSpanEvent>,
        errorCode: ErrorCode?,
    ) = record("add_startup_trace_child_span") {
        target.addStartupTraceChildSpan(name, startTimeMs, endTimeMs, attributes, events, errorCode)
    }

    override fun observeNavigation(activity: Activity, navigationController: Any) =
        record("observe_navigation") { target.observeNavigation(activity, navigationController) }

    override fun createExperiment(id: String, variant: String?, startedAt: Long?): TrackedExperiment =
        errorHandler.guardSdkCode(
            SdkErrorType.PublicApiFail,
            TrackedExperimentImpl(id, variant, startedAt),
        ) { target.createExperiment(id, variant, startedAt) }

    override fun trackExperiment(id: String, variant: String?, startedAt: Long?) =
        record("track_experiment") { target.trackExperiment(id, variant, startedAt) }

    override fun trackExperiments(experiments: List<TrackedExperiment>) =
        record("track_experiment") { target.trackExperiments(experiments) }

    override fun untrackExperiment(id: String, endedAt: Long?) =
        record("untrack_experiment") { target.untrackExperiment(id, endedAt) }

    override fun untrackExperiments(ids: List<String>, endedAt: Long?) =
        record("untrack_experiment") { target.untrackExperiments(ids, endedAt) }

    override fun createFeatureFlag(id: String, variant: String?, startedAt: Long?): TrackedFeatureFlag =
        errorHandler.guardSdkCode(
            SdkErrorType.PublicApiFail,
            TrackedFeatureFlagImpl(id, variant, startedAt),
        ) { target.createFeatureFlag(id, variant, startedAt) }

    override fun trackFeatureFlag(id: String, variant: String?, startedAt: Long?) =
        record("track_feature_flag") { target.trackFeatureFlag(id, variant, startedAt) }

    override fun trackFeatureFlags(flags: List<TrackedFeatureFlag>) =
        record("track_feature_flag") { target.trackFeatureFlags(flags) }

    override fun untrackFeatureFlag(id: String, endedAt: Long?) =
        record("untrack_feature_flag") { target.untrackFeatureFlag(id, endedAt) }

    override fun untrackFeatureFlags(ids: List<String>, endedAt: Long?) =
        record("untrack_feature_flag") { target.untrackFeatureFlags(ids, endedAt) }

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
