package io.embrace.bytecode.config.arch.sdk

import io.embrace.bytecode.config.model.AppExitInfoLocalConfig
import io.embrace.bytecode.config.model.AppLocalConfig
import io.embrace.bytecode.config.model.AppStateLocalConfig
import io.embrace.bytecode.config.model.AutomaticDataCaptureLocalConfig
import io.embrace.bytecode.config.model.BackgroundActivityLocalConfig
import io.embrace.bytecode.config.model.ComposeLocalConfig
import io.embrace.bytecode.config.model.CrashHandlerLocalConfig
import io.embrace.bytecode.config.model.EmbraceVariantConfig
import io.embrace.bytecode.config.model.NetworkLocalConfig
import io.embrace.bytecode.config.model.OpenTelemetryLocalConfig
import io.embrace.bytecode.config.model.SdkLocalConfig
import io.embrace.bytecode.config.model.TapsLocalConfig
import io.embrace.bytecode.config.model.ThreadBlockageLocalConfig
import io.embrace.bytecode.config.model.VariantConfig
import io.embrace.bytecode.config.model.ViewLocalConfig
import io.embrace.bytecode.config.model.WebViewLocalConfig
import org.junit.Test

class EnabledFeatureConfigInstrumentationKtTest {

    private val cfg = VariantConfig(
        "",
        null,
        null,
        null,
        null,
    )

    private val methods = listOf(
        ConfigMethod("isActivityBreadcrumbCaptureEnabled", "()Z", true),
        ConfigMethod("isComposeClickCaptureEnabled", "()Z", true),
        ConfigMethod("isViewClickCoordinateCaptureEnabled", "()Z", true),
        ConfigMethod("isPowerSaveModeCaptureEnabled", "()Z", true),
        ConfigMethod("isNetworkConnectivityCaptureEnabled", "()Z", true),
        ConfigMethod("isThreadBlockageCaptureEnabled", "()Z", true),
        ConfigMethod("isDiskUsageCaptureEnabled", "()Z", true),
        ConfigMethod("isJvmCrashCaptureEnabled", "()Z", true),
        ConfigMethod("isNativeCrashCaptureEnabled", "()Z", true),
        ConfigMethod("isAeiCaptureEnabled", "()Z", true),
        ConfigMethod("is3rdPartySigHandlerDetectionEnabled", "()Z", true),
        ConfigMethod("isBackgroundActivityCaptureEnabled", "()Z", true),
        ConfigMethod("isWebViewBreadcrumbCaptureEnabled", "()Z", true),
        ConfigMethod("isWebViewBreadcrumbQueryParamCaptureEnabled", "()Z", true),
        ConfigMethod(
            "getWebViewBreadcrumbFragmentCapture",
            "()Lio/embrace/android/embracesdk/internal/config/instrumented/schema/WebViewFragmentCapture;",
            "REDACT",
        ),
        ConfigMethod("isFcmPiiDataCaptureEnabled", "()Z", true),
        ConfigMethod("isRequestContentLengthCaptureEnabled", "()Z", true),
        ConfigMethod("isOkHttpResponseBodySizeCaptureEnabled", "()Z", true),
        ConfigMethod("isHttpUrlConnectionCaptureEnabled", "()Z", true),
        ConfigMethod("isHucLiteInstrumentationEnabled", "()Z", true),
        ConfigMethod("isNetworkSpanForwardingEnabled", "()Z", true),
        ConfigMethod("isTraceparentInjectionEnabled", "()Z", true),
        ConfigMethod("isUiLoadTracingEnabled", "()Z", true),
        ConfigMethod("isUiLoadTracingTraceAll", "()Z", true),
        ConfigMethod("isEndStartupWithAppReadyEnabled", "()Z", true),
        ConfigMethod("isActivityProcessLifecycleTrackerEnabled", "()Z", true),
    )

    @Test
    fun `test empty cfg`() {
        val instrumentation = createEnabledFeatureConfigInstrumentation(cfg)

        methods.map { it.copy(result = null) }.forEach { method ->
            verifyConfigMethodVisitor(instrumentation, method)
        }
    }

    @Test
    fun `test instrumentation`() {
        val instrumentation = createEnabledFeatureConfigInstrumentation(
            cfg.copy(
                embraceConfig = EmbraceVariantConfig(
                    null,
                    null,
                    true,
                    SdkLocalConfig(
                        threadBlockage = ThreadBlockageLocalConfig(
                            captureUnityThread = true,
                        ),
                        app = AppLocalConfig(
                            reportDiskUsage = true,
                        ),
                        appExitInfoConfig = AppExitInfoLocalConfig(
                            aeiCaptureEnabled = true,
                        ),
                        automaticDataCaptureConfig = AutomaticDataCaptureLocalConfig(
                            powerSaveModeServiceEnabled = true,
                            networkConnectivityServiceEnabled = true,
                            threadBlockageServiceEnabled = true,
                            uiLoadPerfTracingDisabled = false,
                            uiLoadPerfTracingSelectedOnly = false,
                            endStartupWithAppReadyEnabled = true,
                            activityProcessLifecycleTrackerEnabled = true,
                        ),
                        backgroundActivityConfig = BackgroundActivityLocalConfig(
                            backgroundActivityCaptureEnabled = true,
                        ),
                        captureFcmPiiData = true,
                        composeConfig = ComposeLocalConfig(
                            captureComposeOnClick = true,
                        ),
                        crashHandler = CrashHandlerLocalConfig(
                            enabled = true,
                        ),
                        otel = OpenTelemetryLocalConfig(
                            otelKotlinSdkEnabled = false,
                        ),
                        networking = NetworkLocalConfig(
                            captureRequestContentLength = true,
                            captureOkHttpResponseBodySize = true,
                            enableNativeMonitoring = true,
                            enableHucLiteInstrumentation = true,
                            enableNetworkSpanForwarding = true,
                            enableTraceparentInjection = true,
                        ),
                        sigHandlerDetection = true,
                        taps = TapsLocalConfig(
                            captureCoordinates = true,
                        ),
                        webViewConfig = WebViewLocalConfig(
                            captureWebViews = true,
                            captureQueryParams = true,
                            fragmentCapture = WebViewLocalConfig.FragmentCapture.REDACT,
                        ),
                        viewConfig = ViewLocalConfig(
                            enableAutomaticActivityCapture = true,
                        ),
                    ),
                    null,
                ),
            ),
        )
        methods.forEach { method ->
            verifyConfigMethodVisitor(instrumentation, method)
        }
    }

    @Test
    fun `verify disabling ui load traces`() {
        val instrumentation = createEnabledFeatureConfigInstrumentation(
            cfg.copy(
                embraceConfig = EmbraceVariantConfig(
                    null,
                    null,
                    true,
                    SdkLocalConfig(
                        automaticDataCaptureConfig = AutomaticDataCaptureLocalConfig(
                            uiLoadPerfTracingDisabled = true,
                        ),
                    ),
                    null,
                ),
            ),
        )

        listOf(
            ConfigMethod("isUiLoadTracingEnabled", "()Z", false),
            ConfigMethod("isUiLoadTracingTraceAll", "()Z", false),
        ).forEach { method ->
            verifyConfigMethodVisitor(instrumentation, method)
        }
    }

    @Test
    fun `verify enabling only selected activities for ui load traces`() {
        val instrumentation = createEnabledFeatureConfigInstrumentation(
            cfg.copy(
                embraceConfig = EmbraceVariantConfig(
                    null,
                    null,
                    true,
                    SdkLocalConfig(
                        automaticDataCaptureConfig = AutomaticDataCaptureLocalConfig(
                            uiLoadPerfTracingSelectedOnly = true,
                        ),
                    ),
                    null,
                ),
            ),
        )

        listOf(
            ConfigMethod("isUiLoadTracingEnabled", "()Z", true),
            ConfigMethod("isUiLoadTracingTraceAll", "()Z", false),
        ).forEach { method ->
            verifyConfigMethodVisitor(instrumentation, method)
        }
    }

    @Test
    fun `verify disabling and enabling selected ui load traces end up disabling both`() {
        val instrumentation = createEnabledFeatureConfigInstrumentation(
            cfg.copy(
                embraceConfig = EmbraceVariantConfig(
                    null,
                    null,
                    true,
                    SdkLocalConfig(
                        automaticDataCaptureConfig = AutomaticDataCaptureLocalConfig(
                            uiLoadPerfTracingDisabled = true,
                            uiLoadPerfTracingSelectedOnly = true,
                        ),
                    ),
                    null,
                ),
            ),
        )

        listOf(
            ConfigMethod("isUiLoadTracingEnabled", "()Z", false),
            ConfigMethod("isUiLoadTracingTraceAll", "()Z", false),
        ).forEach { method ->
            verifyConfigMethodVisitor(instrumentation, method)
        }
    }

    @Test
    fun `verify not specifying any configuration for ui load traces`() {
        val instrumentation = createEnabledFeatureConfigInstrumentation(
            cfg.copy(
                embraceConfig = EmbraceVariantConfig(
                    null,
                    null,
                    true,
                    SdkLocalConfig(
                        automaticDataCaptureConfig = AutomaticDataCaptureLocalConfig(),
                    ),
                    null,
                ),
            ),
        )

        listOf(
            ConfigMethod("isUiLoadTracingEnabled", "()Z", true),
            ConfigMethod("isUiLoadTracingTraceAll", "()Z", true),
        ).forEach { method ->
            verifyConfigMethodVisitor(instrumentation, method)
        }
    }

    @Test
    fun `the state rendering reaches the SDK as its name, and none where it is not set`() {
        verifyConfigMethodVisitor(
            createEnabledFeatureConfigInstrumentation(cfg),
            ConfigMethod("getStateRendering", "()Ljava/lang/String;", null),
        )
        val instrumentation = createEnabledFeatureConfigInstrumentation(
            cfg.copy(
                embraceConfig = EmbraceVariantConfig(
                    null,
                    null,
                    true,
                    SdkLocalConfig(appState = AppStateLocalConfig(rendering = AppStateLocalConfig.Rendering.VERBOSE)),
                    null,
                ),
            ),
        )
        verifyConfigMethodVisitor(instrumentation, ConfigMethod("getStateRendering", "()Ljava/lang/String;", "verbose"))
    }
}
