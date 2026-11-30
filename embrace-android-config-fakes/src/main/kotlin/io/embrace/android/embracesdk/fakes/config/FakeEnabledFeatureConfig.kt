package io.embrace.android.embracesdk.fakes.config

import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.AppStateRendering
import io.embrace.android.embracesdk.internal.config.instrumented.schema.EnabledFeatureConfig
import io.embrace.android.embracesdk.internal.config.instrumented.schema.WebViewFragmentCapture

class FakeEnabledFeatureConfig(
    base: EnabledFeatureConfig = InstrumentedConfigImpl.enabledFeatures,
    private val activityBreadcrumbCapture: Boolean = base.isActivityBreadcrumbCaptureEnabled(),
    private val composeClickCapture: Boolean = base.isComposeClickCaptureEnabled(),
    private val viewClickCoordCapture: Boolean = base.isViewClickCoordinateCaptureEnabled(),
    private val powerSaveCapture: Boolean = base.isPowerSaveModeCaptureEnabled(),
    private val networkConnectivityCapture: Boolean = base.isNetworkConnectivityCaptureEnabled(),
    private val threadBlockageCapture: Boolean = base.isThreadBlockageCaptureEnabled(),
    private val diskUsageCapture: Boolean = base.isDiskUsageCaptureEnabled(),
    private val jvmCrashCapture: Boolean = base.isJvmCrashCaptureEnabled(),
    private val nativeCrashCapture: Boolean = base.isNativeCrashCaptureEnabled(),
    private val aeiCapture: Boolean = base.isAeiCaptureEnabled(),
    private val sigHandlerDetection: Boolean = base.is3rdPartySigHandlerDetectionEnabled(),
    private val bgActivityCapture: Boolean = base.isBackgroundActivityCaptureEnabled(),
    private val webviewBreadcrumbCapture: Boolean = base.isWebViewBreadcrumbCaptureEnabled(),
    private val webviewQueryCapture: Boolean = base.isWebViewBreadcrumbQueryParamCaptureEnabled(),
    private val webviewFragmentCapture: WebViewFragmentCapture = base.getWebViewBreadcrumbFragmentCapture(),
    private val appStateRendering: AppStateRendering = base.getAppStateRendering(),
    private val fcmPiiCapture: Boolean = base.isFcmPiiDataCaptureEnabled(),
    private val requestContentLengthCapture: Boolean = base.isRequestContentLengthCaptureEnabled(),
    private val okHttpResponseBodySizeCapture: Boolean = base.isOkHttpResponseBodySizeCaptureEnabled(),
    private val httpUrlConnectionCapture: Boolean = base.isHttpUrlConnectionCaptureEnabled(),
    /**
     * Disable [hucLiteInstrumentation] by default so integration tests don't attempt to load this which will cause an error
     */
    private val hucLiteInstrumentation: Boolean = false,
    private val networkSpanForwarding: Boolean = base.isNetworkSpanForwardingEnabled(),
    private val traceparentInjection: Boolean = base.isTraceparentInjectionEnabled(),
    private val uiLoadTracingEnabled: Boolean = base.isUiLoadTracingEnabled(),
    private val uiLoadTracingTraceAll: Boolean = base.isUiLoadTracingTraceAll(),
    private val endStartupWithAppReady: Boolean = base.isEndStartupWithAppReadyEnabled(),
    private val otelKotlinSdkEnabled: Boolean = base.isOtelKotlinSdkEnabled(),
    private val activityProcessLifecycleTracker: Boolean = base.isActivityProcessLifecycleTrackerEnabled(),
) : EnabledFeatureConfig {

    override fun isActivityBreadcrumbCaptureEnabled(): Boolean = activityBreadcrumbCapture
    override fun isComposeClickCaptureEnabled(): Boolean = composeClickCapture
    override fun isViewClickCoordinateCaptureEnabled(): Boolean = viewClickCoordCapture

    override fun isPowerSaveModeCaptureEnabled(): Boolean = powerSaveCapture
    override fun isNetworkConnectivityCaptureEnabled(): Boolean = networkConnectivityCapture
    override fun isThreadBlockageCaptureEnabled(): Boolean = threadBlockageCapture
    override fun isDiskUsageCaptureEnabled(): Boolean = diskUsageCapture
    override fun isJvmCrashCaptureEnabled(): Boolean = jvmCrashCapture
    override fun isNativeCrashCaptureEnabled(): Boolean = nativeCrashCapture
    override fun isAeiCaptureEnabled(): Boolean = aeiCapture
    override fun is3rdPartySigHandlerDetectionEnabled(): Boolean = sigHandlerDetection
    override fun isBackgroundActivityCaptureEnabled(): Boolean = bgActivityCapture
    override fun isWebViewBreadcrumbCaptureEnabled(): Boolean = webviewBreadcrumbCapture
    override fun isWebViewBreadcrumbQueryParamCaptureEnabled(): Boolean = webviewQueryCapture
    override fun getWebViewBreadcrumbFragmentCapture(): WebViewFragmentCapture = webviewFragmentCapture
    override fun getAppStateRendering(): AppStateRendering = appStateRendering
    override fun isFcmPiiDataCaptureEnabled(): Boolean = fcmPiiCapture
    override fun isRequestContentLengthCaptureEnabled(): Boolean = requestContentLengthCapture
    override fun isOkHttpResponseBodySizeCaptureEnabled(): Boolean = okHttpResponseBodySizeCapture
    override fun isHttpUrlConnectionCaptureEnabled(): Boolean = httpUrlConnectionCapture
    override fun isHucLiteInstrumentationEnabled(): Boolean = hucLiteInstrumentation
    override fun isNetworkSpanForwardingEnabled(): Boolean = networkSpanForwarding
    override fun isTraceparentInjectionEnabled(): Boolean = traceparentInjection
    override fun isUiLoadTracingEnabled(): Boolean = uiLoadTracingEnabled
    override fun isUiLoadTracingTraceAll(): Boolean = uiLoadTracingTraceAll
    override fun isEndStartupWithAppReadyEnabled(): Boolean = endStartupWithAppReady
    override fun isOtelKotlinSdkEnabled(): Boolean = otelKotlinSdkEnabled
    override fun isActivityProcessLifecycleTrackerEnabled(): Boolean = activityProcessLifecycleTracker
}
