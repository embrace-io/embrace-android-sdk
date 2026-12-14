package io.embrace.android.embracesdk.internal.injection

import android.content.Context
import android.content.pm.ApplicationInfo
import io.embrace.android.embracesdk.core.BuildConfig
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.capture.metadata.AppEnvironment
import io.embrace.android.embracesdk.internal.capture.metadata.EmbraceMetadataService
import io.embrace.android.embracesdk.internal.capture.metadata.MetadataService
import io.embrace.android.embracesdk.internal.capture.metadata.RnBundleIdTracker
import io.embrace.android.embracesdk.internal.capture.metadata.RnBundleIdTrackerImpl
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageService
import io.embrace.android.embracesdk.internal.envelope.log.LogEnvelopeSource
import io.embrace.android.embracesdk.internal.envelope.log.LogEnvelopeSourceImpl
import io.embrace.android.embracesdk.internal.envelope.log.LogPayloadSourceImpl
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.metadata.SdkVersionInfo
import io.embrace.android.embracesdk.internal.envelope.resource.DeviceImpl
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSourceImpl
import io.embrace.android.embracesdk.internal.envelope.resource.InstallSourceTracker
import io.embrace.android.embracesdk.internal.envelope.resource.readInstallSource
import io.embrace.android.embracesdk.internal.envelope.session.OtelPayloadMapper
import io.embrace.android.embracesdk.internal.envelope.session.SessionPartEnvelopeSource
import io.embrace.android.embracesdk.internal.envelope.session.SessionPartEnvelopeSourceImpl
import io.embrace.android.embracesdk.internal.envelope.session.SessionPartPayloadSourceImpl
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.resurrection.PayloadResurrectionService
import io.embrace.android.embracesdk.internal.resurrection.PayloadResurrectionServiceImpl
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker

fun createRnBundleIdTracker(
    context: Context,
    configService: ConfigService,
    stateStore: PersistedSdkStateStore,
    worker: BackgroundWorker,
    errorHandler: ErrorHandler,
): RnBundleIdTracker = RnBundleIdTrackerImpl(
    { context.assets.open(it) },
    configService,
    stateStore,
    worker,
    errorHandler,
).apply { startAsyncRetrieval() }

fun createHostedSdkVersionInfo(
    appFramework: AppFramework,
    stateStore: PersistedSdkStateStore,
    errorHandler: ErrorHandler,
): SdkVersionInfo = SdkVersionInfo(stateStore, errorHandler, appFramework)

fun createEnvelopeResourceSource(
    context: Context,
    configService: ConfigService,
    worker: BackgroundWorker,
    systemInfo: SystemInfo,
    versionChecker: VersionChecker,
    errorHandler: ErrorHandler,
    hostedSdkVersionInfo: SdkVersionInfo,
    stateStore: PersistedSdkStateStore,
    rnBundleIdTracker: Lazy<RnBundleIdTracker>,
    useKotlinSdkProvider: () -> Boolean,
): EnvelopeResourceSource {
    val appEnvironment = EmbTrace.trace("app-environment-init") {
        AppEnvironment(
            isDebug = with(context.applicationInfo) {
                flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            },
        )
    }
    val installSourceTracker = InstallSourceTracker(
        reader = { readInstallSource(context.packageManager, context.packageName, versionChecker) },
        backgroundWorker = worker,
        errorHandler = errorHandler,
    )
    val device = EmbTrace.trace("device-init") {
        DeviceImpl(
            windowManagerProvider = { context.getSystemServiceSafe(Context.WINDOW_SERVICE) },
            backgroundWorker = worker,
            systemInfo = systemInfo,
            errorHandler = errorHandler,
            versionChecker = versionChecker,
        ).apply { startAsyncRetrieval() }
    }
    return EmbTrace.trace("resource-source-impl-init") {
        EnvelopeResourceSourceImpl(
            hosted = hostedSdkVersionInfo,
            stateStore = stateStore,
            environment = appEnvironment.environment,
            configService = configService,
            device = device,
            rnBundleIdProvider = { rnBundleIdTracker.value.getReactNativeBundleId() },
            installSourceProvider = { installSourceTracker.installSource },
            useKotlinSdkProvider = useKotlinSdkProvider,
            errorHandler = errorHandler,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toIntOrNull(),
        ).apply {
            device.addChangeListener(::notifyIfChanged)
            hostedSdkVersionInfo.addChangeListener(::notifyIfChanged)
            installSourceTracker.startAsyncRetrieval(::notifyIfChanged)

            if (configService.appFramework == AppFramework.ReactNative) {
                rnBundleIdTracker.value.addChangeListener(::notifyIfChanged)
            }
        }
    }
}

fun createSessionPartEnvelopeSource(
    symbolMap: Map<String, String>?,
    currentSessionPartSpan: CurrentSessionPartSpan,
    spanRepository: SpanRepository,
    otelPayloadMapper: OtelPayloadMapper?,
    processStateTracker: ProcessStateTracker,
    clock: Clock,
    errorHandler: ErrorHandler,
    envelopeMetadataSource: EnvelopeMetadataSource,
    resourceSource: EnvelopeResourceSource,
): SessionPartEnvelopeSource {
    val partPayloadSource = EmbTrace.trace("part-payload-source-init") {
        SessionPartPayloadSourceImpl(
            symbolMap,
            currentSessionPartSpan,
            spanRepository,
            otelPayloadMapper,
            processStateTracker,
            clock,
            errorHandler,
        )
    }
    return SessionPartEnvelopeSourceImpl(envelopeMetadataSource, resourceSource, partPayloadSource)
}

fun createLogEnvelopeSource(
    logSink: LogSink,
    envelopeMetadataSource: EnvelopeMetadataSource,
    resourceSource: EnvelopeResourceSource,
    cachedLogEnvelopeStore: CachedLogEnvelopeStore?,
): LogEnvelopeSource {
    val logPayloadSource = EmbTrace.trace("log-payload-source-init") {
        LogPayloadSourceImpl(logSink)
    }
    return LogEnvelopeSourceImpl(envelopeMetadataSource, resourceSource, logPayloadSource, cachedLogEnvelopeStore)
}

fun createMetadataService(
    context: Context,
    configService: ConfigService,
    clock: Clock,
    worker: BackgroundWorker,
): MetadataService = EmbraceMetadataService(context, configService, clock, worker)

fun createPayloadResurrectionService(
    intakeService: IntakeService,
    payloadStorageService: PayloadStorageService,
    cacheStorageService: PayloadStorageService,
    cachedLogEnvelopeStore: CachedLogEnvelopeStore,
    errorHandler: ErrorHandler,
    serializer: PlatformSerializer,
): PayloadResurrectionService = PayloadResurrectionServiceImpl(
    intakeService = intakeService,
    payloadStorageService = payloadStorageService,
    cacheStorageService = cacheStorageService,
    cachedLogEnvelopeStore = cachedLogEnvelopeStore,
    errorHandler = errorHandler,
    serializer = serializer,
)
