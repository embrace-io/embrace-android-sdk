package io.embrace.android.embracesdk.internal.api.delegate

import android.content.Context
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.internal.FlutterInternalInterface
import io.embrace.android.embracesdk.internal.InternalInterfaceApi
import io.embrace.android.embracesdk.internal.ReactNativeInternalInterface
import io.embrace.android.embracesdk.internal.UnityInternalInterface
import io.embrace.android.embracesdk.internal.api.LogsApi
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.schema.EmbType.System.ReactNativeCrash.embAndroidReactNativeCrashJsException
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.capture.metadata.RnBundleIdTracker
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.instrumentation.crash.jvm.JvmCrashDataSource
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logs.LogExceptionType
import io.embrace.android.embracesdk.internal.payload.JsException
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.encodeToUTF8String
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes

internal class HostedSdkInternalInterfaceImpl(
    private val logsApi: LogsApi,
    private val configService: ConfigService,
    private val resourceSource: EnvelopeResourceSource,
    private val instrumentationRegistry: InstrumentationRegistry,
    private val serializer: PlatformSerializer,
    private val rnBundleIdTracker: Lazy<RnBundleIdTracker>,
    private val hostedSdkVersionInfo: HostedSdkVersionInfo,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
    private val clock: Clock,
    private val stateRecorder: StateRecorder?,
    private val stateCounter: StateCounter = StateCounter.NONE,
) : EmbraceInternalInterface,
    ReactNativeInternalInterface,
    UnityInternalInterface,
    FlutterInternalInterface,
    InternalInterfaceApi {

    override val internalInterface: EmbraceInternalInterface = this
    override val reactNativeInternalInterface: ReactNativeInternalInterface = this
    override val unityInternalInterface: UnityInternalInterface = this
    override val flutterInternalInterface: FlutterInternalInterface = this

    override fun isNetworkSpanForwardingEnabled(): Boolean = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, false) {
        configService.networkSpanForwardingBehavior.isNetworkSpanForwardingEnabled()
    }

    override fun addEnvelopeResource(key: String, value: String) = record("add_envelope_resource") {
        resourceSource.add(key, value)
    }

    /**
     * Passes the report to the data source that declared the state, which validates it like its own changes. A report for a name
     * that no data source declared is discarded and counted.
     */
    override fun reportState(name: String, value: String, timeMs: Long) = record("report_state") {
        val recorder = stateRecorder ?: return@record
        val receiver = recorder.hostedReceiverFor(name)
        if (receiver == null) {
            stateCounter.count(StateCount.UNDECLARED_UPDATE)
        } else {
            receiver.onHostedReport(value, timeMs)
        }
    }

    override fun getSdkCurrentTimeMs(): Long = errorHandler.guardSdkCode(SdkErrorType.InternalInterfaceFail, 0L) {
        clock.now()
    }

    override fun setHostedSdkVersion(version: String?) = record("set_hosted_sdk_version") {
        updateHostedSdkVersion(version)
    }

    override fun setHostedPlatformVersion(version: String?) = record("set_hosted_platform_version") {
        updateHostedPlatformVersion(version)
    }

    override fun logUnhandledJsException(
        name: String,
        message: String,
        type: String?,
        stacktrace: String?,
    ) = record("log_unhandled_js_exception") {
        val dataSource = instrumentationRegistry.findByType(JvmCrashDataSource::class)
        dataSource?.telemetryModifier = { attributes ->
            val exception = JsException(name, message, type, stacktrace)
            attributes.setAttribute(
                embAndroidReactNativeCrashJsException,
                encodeToUTF8String(
                    serializer.toJson(exception, JsException.serializer()),
                ),
            )
            SchemaType.ReactNativeCrash(attributes)
        }
    }

    override fun setJavaScriptPatchNumber(number: String?) = record("set_javascript_patch_number") {
        if (!number.isNullOrEmpty()) {
            hostedSdkVersionInfo.update { javaScriptPatchNumber = number }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setReactNativeSdkVersion(version: String?) = record("set_react_native_sdk_version") {
        updateHostedSdkVersion(version)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setReactNativeVersionNumber(version: String?) = record("set_react_native_version_number") {
        updateHostedPlatformVersion(version)
    }

    override fun setJavaScriptBundleUrl(context: Context, url: String) = record("set_javascript_bundle_url") {
        rnBundleIdTracker.value.setReactNativeBundleId(url)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setUnityMetaData(
        unityVersion: String?,
        buildGuid: String?,
        unitySdkVersion: String?,
    ) = record("set_unity_metadata") {
        if (unityVersion == null || buildGuid == null) {
            val sdkVersionMessage = unitySdkVersion ?: "null or previous than 1.7.5"
            errorHandler.log(
                "Unity metadata is corrupted or malformed. Unity version is " +
                    unityVersion + ", Unity build id is " + buildGuid +
                    " and Unity SDK version is " + sdkVersionMessage,
                severity = ErrorHandler.Severity.ERROR,
            )
        } else if (unitySdkVersion != null) {
            hostedSdkVersionInfo.update {
                hostedPlatformVersion = unityVersion
                hostedSdkVersion = unitySdkVersion
                unityBuildIdNumber = buildGuid
            }
        }
    }

    override fun setUnityBuildGuid(buildGuid: String?) = record("set_unity_build_guid") {
        if (!buildGuid.isNullOrEmpty()) {
            hostedSdkVersionInfo.update { unityBuildIdNumber = buildGuid }
        }
    }

    override fun logUnhandledUnityException(name: String, message: String, stacktrace: String?) =
        record("log_unhandled_unity_exception") {
            logUnityException(name, message, stacktrace, LogExceptionType.UNHANDLED)
        }

    override fun logHandledUnityException(name: String, message: String, stacktrace: String?) =
        record("log_handled_unity_exception") {
            logUnityException(name, message, stacktrace, LogExceptionType.HANDLED)
        }

    private fun logUnityException(
        name: String?,
        message: String,
        stacktrace: String?,
        exceptionType: LogExceptionType,
    ) {
        val attrs = mutableMapOf(
            "emb.type" to "sys.exception",
            EmbSessionAttributes.EMB_PRIVATE_SEND_MODE to "immediate",
            ExceptionAttributes.EXCEPTION_MESSAGE to message,
        )

        // add exception name + message attrs
        name?.let { attrs[ExceptionAttributes.EXCEPTION_TYPE] = it }
        stacktrace?.let { attrs[ExceptionAttributes.EXCEPTION_STACKTRACE] = it }

        if (exceptionType != LogExceptionType.NONE) {
            attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING] = exceptionType.value
        }

        logsApi.logMessage(
            severity = Severity.ERROR,
            message = "Unity exception",
            properties = attrs,
        )
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setEmbraceFlutterSdkVersion(version: String?) = record("set_embrace_flutter_sdk_version") {
        updateHostedSdkVersion(version)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setDartVersion(version: String?) = record("set_dart_version") {
        updateHostedPlatformVersion(version)
    }

    private fun updateHostedSdkVersion(version: String?) {
        if (!version.isNullOrEmpty()) {
            hostedSdkVersionInfo.update { hostedSdkVersion = version }
        }
    }

    private fun updateHostedPlatformVersion(version: String?) {
        if (!version.isNullOrEmpty()) {
            hostedSdkVersionInfo.update { hostedPlatformVersion = version }
        }
    }

    /**
     * Records usage of the internal API [name] then performs [call], reporting anything it throws as an SDK error.
     */
    private fun record(name: String, call: () -> Unit) = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) {
        telemetryService.onPublicApiCalled(name)
        call()
    }
}
