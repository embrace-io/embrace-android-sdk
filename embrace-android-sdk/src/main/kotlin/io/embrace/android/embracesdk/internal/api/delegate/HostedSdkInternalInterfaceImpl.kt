package io.embrace.android.embracesdk.internal.api.delegate

import android.content.Context
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.internal.InternalInterfaceApi
import io.embrace.android.embracesdk.internal.ReactNativeInternalInterface
import io.embrace.android.embracesdk.internal.UnityInternalInterface
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.schema.EmbType.System.ReactNativeCrash.embAndroidReactNativeCrashJsException
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.capture.metadata.RnBundleIdTracker
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.instrumentation.crash.jvm.JvmCrashDataSource
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.JsException
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.encodeToUTF8String

internal class HostedSdkInternalInterfaceImpl(
    private val configService: ConfigService,
    private val resourceSource: EnvelopeResourceSource,
    private val instrumentationRegistry: InstrumentationRegistry,
    private val serializer: PlatformSerializer,
    private val rnBundleIdTracker: Lazy<RnBundleIdTracker>,
    private val hostedSdkVersionInfo: HostedSdkVersionInfo,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
) : EmbraceInternalInterface,
    ReactNativeInternalInterface,
    UnityInternalInterface,
    InternalInterfaceApi {

    override val internalInterface: EmbraceInternalInterface = this
    override val reactNativeInternalInterface: ReactNativeInternalInterface = this
    override val unityInternalInterface: UnityInternalInterface = this

    override fun isNetworkSpanForwardingEnabled(): Boolean = errorHandler.guardSdkCode(SdkErrorType.PublicApiFail, false) {
        configService.networkSpanForwardingBehavior.isNetworkSpanForwardingEnabled()
    }

    override fun addEnvelopeResource(key: String, value: String) = record("add_envelope_resource") {
        resourceSource.add(key, value)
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

    override fun setJavaScriptBundleUrl(context: Context, url: String) = record("set_javascript_bundle_url") {
        rnBundleIdTracker.value.setReactNativeBundleId(url)
    }

    override fun setUnityBuildGuid(buildGuid: String?) = record("set_unity_build_guid") {
        if (!buildGuid.isNullOrEmpty()) {
            hostedSdkVersionInfo.update { unityBuildIdNumber = buildGuid }
        }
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
