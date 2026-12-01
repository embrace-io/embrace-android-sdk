package io.embrace.android.embracesdk.internal.config.instrumented.schema

/**
 * Declares what features are enabled/disabled across the entire SDK.
 */
interface EnabledFeatureConfig {

    /**
     * Gates activity lifecycle breadcrumb capture.
     *
     * sdk_config.view_config.enable_automatic_activity_capture
     */
    fun isActivityBreadcrumbCaptureEnabled(): Boolean = true

    /**
     * Gates compose click capture
     *
     * sdk_config.compose.capture_compose_onclick
     */
    fun isComposeClickCaptureEnabled(): Boolean = false

    /**
     * Gates view click coordinate capture
     *
     * sdk_config.taps.capture_coordinates
     */
    fun isViewClickCoordinateCaptureEnabled(): Boolean = false

    /**
     * Gates power save mode capture
     *
     * sdk_config.automatic_data_capture.power_save_mode_info
     */
    fun isPowerSaveModeCaptureEnabled(): Boolean = true

    /**
     * Gates network connectivity capture
     *
     * sdk_config.automatic_data_capture.network_connectivity_info
     */
    fun isNetworkConnectivityCaptureEnabled(): Boolean = true

    /**
     * Gates thread blockage capture
     *
     * sdk_config.automatic_data_capture.anr_info
     */
    fun isThreadBlockageCaptureEnabled(): Boolean = true

    /**
     * Gates disk usage capture
     *
     * sdk_config.app.report_disk_usage
     */
    fun isDiskUsageCaptureEnabled(): Boolean = true

    /**
     * Gates JVM crash handler
     *
     * sdk_config.crash_handler.enabled
     */
    fun isJvmCrashCaptureEnabled(): Boolean = true

    /**
     * Gates native crash handler
     *
     * ndk_enabled
     */
    fun isNativeCrashCaptureEnabled(): Boolean = true

    /**
     * Gates AEI capture
     *
     * sdk_config.app_exit_info.aei_enabled
     */
    fun isAeiCaptureEnabled(): Boolean = true

    /**
     * Gates 3rd party signal handler detection
     *
     * sdk_config.sig_handler_detection
     */
    fun is3rdPartySigHandlerDetectionEnabled(): Boolean = false

    /**
     * Gates background activity capture
     *
     * sdk_config.background_activity.capture_enabled
     */
    fun isBackgroundActivityCaptureEnabled(): Boolean = false

    /**
     * Gates WebView breadcrumb capture
     *
     * sdk_config.webview.enable
     */
    fun isWebViewBreadcrumbCaptureEnabled(): Boolean = true

    /**
     * Gates query parameter capture in WebView breadcrumbs
     *
     * sdk_config.webview.capture_query_params
     */
    fun isWebViewBreadcrumbQueryParamCaptureEnabled(): Boolean = true

    /**
     * How the URL fragment is captured in WebView breadcrumbs.
     *
     * sdk_config.webview.fragment_capture
     */
    fun getWebViewBreadcrumbFragmentCapture(): WebViewFragmentCapture = WebViewFragmentCapture.KEEP

    /**
     * The name of the constant of [StateRendering] the app chose, or null if it did not choose.
     *
     * sdk_config.app_state.rendering
     */
    fun getStateRenderingName(): String? = null

    /**
     * How app state is rendered, or null if the app did not choose or chose one this SDK does not know.
     */
    fun getStateRendering(): StateRendering? =
        getStateRenderingName()?.let { name -> StateRendering.entries.firstOrNull { it.name == name } }

    /**
     * Gates whether the FCM feature should capture PII data
     *
     * sdk_config.capture_fcm_pii_data
     */
    fun isFcmPiiDataCaptureEnabled(): Boolean = false

    /**
     * Gates whether request content length should be captured
     *
     * sdk_config.networking.capture_request_content_length
     */
    fun isRequestContentLengthCaptureEnabled(): Boolean = false

    /**
     * Gates whether the size of an OkHttp response body is captured when the response has no
     * Content-Length header. Determining the size in that case requires buffering the entire body
     * into memory, which can cause excessive heap usage or OOM for large/streaming responses, so
     * this is disabled by default.
     *
     * sdk_config.networking.capture_okhttp_response_body_size
     */
    fun isOkHttpResponseBodySizeCaptureEnabled(): Boolean = false

    /**
     * Gates whether HttpUrlConnection network requests should be captured
     *
     * sdk_config.networking.enable_native_monitoring
     */
    fun isHttpUrlConnectionCaptureEnabled(): Boolean = false

    /**
     * Gates whether HUC Lite instrumentation should be enabled
     *
     * sdk_config.networking.enable_huc_lite_instrumentation
     */
    fun isHucLiteInstrumentationEnabled(): Boolean = true

    /**
     * Gates whether network span forwarding should be enabled
     *
     * sdk_config.networking.enable_network_span_forwarding
     */
    fun isNetworkSpanForwardingEnabled(): Boolean = false

    /**
     * Gates whether the W3C traceparent header should be injected on outgoing network requests one is not already present.
     * This is required to be enabled for network span forwarding to work.
     *
     * sdk_config.networking.enable_traceparent_injection
     */
    fun isTraceparentInjectionEnabled(): Boolean = false

    /**
     * Gates whether the SDK will capture traces for the performance of the opening of Activities.
     *
     * Will be true if sdk_config.automatic_data_capture.ui_load_tracing_disabled is not true
     */
    fun isUiLoadTracingEnabled(): Boolean = true

    /**
     * Gates whether the SDK will default to automatically capture traces for the performance of the opening of all Activities.
     *
     * Will be true NEITHER of the following is true:
     * - sdk_config.automatic_data_capture.ui_load_tracing_disabled
     * - sdk_config.automatic_data_capture.ui_load_tracing_selected_only
     */
    fun isUiLoadTracingTraceAll(): Boolean = true

    /**
     * Requires appReady() to be invoked manually to end appStartup. If that is not called before the app backgrounds, it is considered
     * to have been abandoned.
     *
     * Will be true only if sdk_config.automatic_data_capture.end_startup_with_app_ready is true
     */
    fun isEndStartupWithAppReadyEnabled(): Boolean = false

    /**
     * Gates whether opentelemetry-kotlin-implementation should be used instead of opentelemetry-kotlin-compat. Defaults to false.
     *
     * sdk_config.otel.enable_otel_kotlin_sdk
     */
    fun isOtelKotlinSdkEnabled(): Boolean = false

    /**
     * Gates whether the activity-callback-based process lifecycle tracker is used to detect
     * foreground/background transitions instead of the androidx ProcessLifecycleOwner implementation.
     *
     * sdk_config.automatic_data_capture.activity_process_lifecycle_tracker_enabled
     */
    fun isActivityProcessLifecycleTrackerEnabled(): Boolean = false
}
