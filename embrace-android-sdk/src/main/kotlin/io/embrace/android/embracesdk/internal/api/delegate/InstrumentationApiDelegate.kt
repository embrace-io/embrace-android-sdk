package io.embrace.android.embracesdk.internal.api.delegate

import android.app.Activity
import io.embrace.android.embracesdk.api.InstrumentationApi
import io.embrace.android.embracesdk.internal.api.ViewTrackingApi
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationTrackingService
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.instrumentation.startup.AppStartupDataCollector
import io.embrace.android.embracesdk.internal.instrumentation.startup.activity.UiLoadDataListener
import io.embrace.android.embracesdk.internal.instrumentation.startup.activity.traceInstanceId
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanDsl

internal class InstrumentationApiDelegate(
    private val clock: Clock,
    private val otelLimitsConfig: OtelLimitsConfig,
    private val uiLoadTraceEmitter: UiLoadDataListener?,
    private val appStartupDataCollector: AppStartupDataCollector,
    private val navigationTrackingService: NavigationTrackingService,
    private val viewTrackingApi: ViewTrackingApi,
) : InstrumentationApi {

    @Volatile
    var applicationInitStartMs: Long? = null

    override fun appReady() {
        appStartupDataCollector.appReady(timestampMs = clock.now())
    }

    override fun activityLoaded(activity: Activity) {
        uiLoadTraceEmitter?.complete(traceInstanceId(activity), clock.now())
    }

    override fun getSdkCurrentTimeMs(): Long = clock.now()

    override fun addLoadTraceAttribute(activity: Activity, key: String, value: Any) {
        uiLoadTraceEmitter?.addAttribute(traceInstanceId(activity), key, value.toAttributeValue())
    }

    override fun addLoadTraceChildSpan(
        activity: Activity,
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        action: (SpanDsl.() -> Unit)?,
    ) {
        val data = collect(action)
        uiLoadTraceEmitter?.addChildSpan(
            instanceId = traceInstanceId(activity),
            name = name,
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
            attributes = data.attributes,
            events = data.events,
            errorCode = errorCode.toErrorCodeAttribute(),
        )
    }

    override fun addStartupTraceAttribute(key: String, value: Any) {
        appStartupDataCollector.addAttribute(key, value.toAttributeValue())
    }

    override fun addStartupTraceChildSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        action: (SpanDsl.() -> Unit)?,
    ) {
        val data = collect(action)
        appStartupDataCollector.addTrackedInterval(
            name = name,
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
            attributes = data.attributes,
            events = data.events,
            errorCode = errorCode?.toErrorCodeAttribute(),
        )
    }

    override fun observeNavigation(activity: Activity, navigationController: Any) {
        navigationTrackingService.trackNavigation(activity, navigationController)
    }

    override fun startView(name: String): Boolean = viewTrackingApi.startView(name)

    override fun endView(name: String): Boolean = viewTrackingApi.endView(name)

    override fun applicationInitStart() {
        if (applicationInitStartMs == null) {
            applicationInitStartMs = clock.now()
        }
    }

    override fun applicationInitEnd() {
        applicationInitStartMs?.let { appStartupDataCollector.applicationInitStart(it) }
        appStartupDataCollector.applicationInitEnd()
    }

    private fun collect(action: (SpanDsl.() -> Unit)?): ChildSpanDataCollector =
        ChildSpanDataCollector(clock, otelLimitsConfig.getExceptionEventName()).apply { action?.invoke(this) }

    private fun ErrorCode?.toErrorCodeAttribute(): ErrorCodeAttribute? {
        return when (this) {
            ErrorCode.Failure -> ErrorCodeAttribute.Failure
            ErrorCode.Unknown -> ErrorCodeAttribute.Unknown
            ErrorCode.UserAbandon -> ErrorCodeAttribute.UserAbandon
            null -> null
        }
    }
}
