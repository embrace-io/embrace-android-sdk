package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.internal.config.behavior.BehaviorThresholdCheck
import io.embrace.android.embracesdk.internal.config.behavior.NetworkBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.NetworkSpanForwardingBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.TraceparentInjectionBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.UserSessionBehaviorImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.InstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.resolveConfig
import io.embrace.android.embracesdk.internal.config.rollout.PCT_ROLLOUT_FLAGS
import io.embrace.android.embracesdk.internal.config.rollout.STATE_V2_ROLLOUT_CODE
import io.embrace.android.embracesdk.internal.config.source.CombinedRemoteConfigSource
import io.embrace.android.embracesdk.internal.config.source.RemoteConfigSource
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.payload.NativeSymbols
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.ByteString.Companion.decodeBase64

/**
 * Loads configuration for the app from the Embrace API.
 */
class ConfigServiceImpl(
    private val instrumentedConfig: InstrumentedConfig,
    private val persistedConfig: PersistedConfig,
    worker: BackgroundWorker,
    private val serializer: PlatformSerializer,
    remoteConfigSource: RemoteConfigSource,
    private val primaryAbi: String,
    private val errorHandler: ErrorHandler,
    private val hasConfiguredOtlpExport: () -> Boolean,
) : ConfigService {

    override val buildInfo: BuildInfo = with(instrumentedConfig.project) {
        BuildInfo(
            getBuildId(),
            getBuildType(),
            getBuildFlavor(),
            getReactNativeBundleId(),
            getVersionName() ?: "UNKNOWN",
            getVersionCode() ?: "UNKNOWN",
            getPackageName() ?: "UNKNOWN",
        )
    }

    private val combinedRemoteConfigSource: CombinedRemoteConfigSource? = run {
        val store = persistedConfig.store ?: return@run null
        CombinedRemoteConfigSource(
            store = store,
            response = persistedConfig.response,
            httpSource = remoteConfigSource,
            worker = worker,
            errorHandler = errorHandler,
        )
    }

    override val deviceId: String by lazy { persistedConfig.deviceId }

    private val remoteConfig: RemoteConfig? = persistedConfig.remoteConfig

    private val thresholdCheck: BehaviorThresholdCheck = persistedConfig.thresholdCheck

    override val config: EmbraceConfig =
        resolveConfig(instrumentedConfig, remoteConfig, lazy(thresholdCheck::getNormalizedDeviceId))
    override val sessionBehavior = UserSessionBehaviorImpl(remoteConfig)
    override val networkBehavior =
        NetworkBehaviorImpl(instrumentedConfig, remoteConfig, persistedConfig.configDeliveredAt)
    override val traceparentInjectionBehavior =
        TraceparentInjectionBehaviorImpl(thresholdCheck, instrumentedConfig, remoteConfig)
    override val networkSpanForwardingBehavior =
        NetworkSpanForwardingBehaviorImpl(traceparentInjectionBehavior, thresholdCheck, instrumentedConfig, remoteConfig)
    override val otelBehavior = persistedConfig.otelBehavior

    override val stateCaptureV2Enabled: Boolean by lazy {
        with(config) {
            autoDataCapture.stateCaptureEnabled && autoDataCapture.stateCaptureV2Enabled && persistence.multiFileEnabled
        } && otelBehavior.shouldUseKotlinSdk()
    }

    override val enabledPctRollouts: List<String> by lazy {
        val cfg = remoteConfig ?: return@lazy emptyList()
        val codes = PCT_ROLLOUT_FLAGS.mapNotNull { (code, selector) ->
            code.takeIf { isPartialRolloutForDevice(selector(cfg)) }
        }
        // reported only when v2 is active, so the code identifies v2 data rather than the device's bucket
        if (stateCaptureV2Enabled && isPartialRolloutForDevice(cfg.pctStateCaptureV2Enabled)) {
            codes + STATE_V2_ROLLOUT_CODE
        } else {
            codes
        }
    }

    private fun isPartialRolloutForDevice(pct: Float?): Boolean =
        pct != null && pct > 0 && pct < 100 && thresholdCheck.isBehaviorEnabled(pct)

    override val appId: String? = run {
        val id = instrumentedConfig.project.getAppId()
        require(!id.isNullOrEmpty() || hasConfiguredOtlpExport()) {
            "No appId supplied in embrace-config.json. This is required if you want to " +
                "send data to Embrace, unless you configure an OTel exporter and add" +
                " embrace.disableMappingFileUpload=true to gradle.properties."
        }
        id
    }

    override fun isOnlyUsingOtelExporters(): Boolean = appId.isNullOrEmpty()

    override fun scheduleConfigRequests() {
        combinedRemoteConfigSource?.scheduleConfigRequests()
    }

    override val appFramework: AppFramework = instrumentedConfig.project.getAppFramework()?.let {
        AppFramework.fromString(it)
    } ?: AppFramework.NATIVE

    override val nativeSymbolMap: Map<String, String>? by lazy {
        getNativeSymbols()?.let {
            val arch = primaryAbi

            when {
                it.symbols.containsKey(arch) -> it.symbols[arch]

                // Uses arm-v7 symbols for arm64 if no symbols for arm64 found.
                arch == ARM_64_NAME -> it.symbols[ARM_ABI_V7_NAME]

                // Uncommon 64 bits arch, uses x86 symbols for x86-64 if no symbols for x86-64 found.
                arch == ARCH_X86_64_NAME -> it.symbols[ARCH_X86_NAME]

                else -> null
            } ?: emptyMap()
        }
    }

    private fun getNativeSymbols(): NativeSymbols? = errorHandler.guardSdkCode(SdkErrorType.InvalidNativeSymbols, null) {
        val encodedSymbols = instrumentedConfig.symbols.getBase64SharedObjectFilesMap() ?: return@guardSdkCode null
        val decodedSymbols: String = requireNotNull(encodedSymbols.decodeBase64()) { "invalid base64 symbols" }.utf8()
        serializer.fromJson(decodedSymbols, NativeSymbols.serializer())
    }

    private companion object {
        const val ARM_ABI_V7_NAME = "armeabi-v7a"
        const val ARM_64_NAME = "arm64-v8a"
        const val ARCH_X86_NAME = "x86"
        const val ARCH_X86_64_NAME = "x86_64"
    }
}
