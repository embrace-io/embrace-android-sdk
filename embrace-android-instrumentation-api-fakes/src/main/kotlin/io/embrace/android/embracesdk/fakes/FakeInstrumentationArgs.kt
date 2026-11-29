package io.embrace.android.embracesdk.fakes

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParents
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.storage.SdkStorageImpl
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.state.StateCaptureSettings
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.network.NetworkSpanParent
import io.embrace.android.embracesdk.network.http.HttpRequestInfo
import okio.FileSystem
import java.io.File
import java.util.UUID

class FakeInstrumentationArgs(
    override val application: Application = Application(),
    override val configService: FakeConfigService = FakeConfigService(),
    override val context: Context = application,
    override val destination: FakeTelemetryDestination = FakeTelemetryDestination(),
    override val errorHandler: FakeErrorHandler = FakeErrorHandler(),
    override val clock: FakeClock = FakeClock(),
    override val versionChecker: VersionChecker = BuildVersionChecker,
    override val systemInfo: SystemInfo = SystemInfo(),
    override val deliveredAeiStore: FakeDeliveredAeiStore = FakeDeliveredAeiStore(),
    override val networkCaptureRuleStore: FakeNetworkCaptureRuleStore = FakeNetworkCaptureRuleStore(),
    override val serializer: PlatformSerializer = TestPlatformSerializer(),
    override val uuidSource: UuidSource = TestUuidSource(),
    override val ordinalStore: OrdinalStore = FakeOrdinalStore(),
    override val processIdentifier: String = "fake-process-id",
    override val processStateTracker: ProcessStateTracker = FakeProcessStateTracker(),
    override val telemetryService: InternalTelemetryService = FakeInternalTelemetryService(),
    override val packageInfo: PackageInfo? = null,
    override val sdkStorage: SdkStorage = SdkStorageImpl(
        FileSystem.SYSTEM,
        FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "fake-sdk-storage-${UUID.randomUUID()}",
        errorHandler,
    ),
    val backgroundWorkerSupplier: (worker: Worker.Background) -> BackgroundWorker = { fakeBackgroundWorker() },
    val priorityWorkerSupplier: (worker: Worker.Priority) -> PriorityWorker<*> = { fakePriorityWorker<Any>() },
    val sessionPartIdSupplier: () -> String? = { null },
    val userSessionIdSupplier: () -> String? = { null },
    val activeSessionIdsSupplier: () -> SessionIdsSnapshot = { SessionIdsSnapshot("", "") },
    val sessionChangeListeners: MutableList<SessionPartChangeListener> = mutableListOf(),
    val sessionEndListeners: MutableList<SessionPartEndListener> = mutableListOf(),
    val systemServiceSupplier: (name: String) -> Any? = { null },
    override val eventBus: EventBus = EventBus(errorHandler),
    override val stateCapture: StateCaptureSettings = StateCaptureSettings.DISABLED,
) : InstrumentationArgs {

    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = backgroundWorkerSupplier(worker)

    @Suppress("UNCHECKED_CAST")
    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> {
        return priorityWorkerSupplier(worker) as PriorityWorker<T>
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> systemService(name: String): T? = systemServiceSupplier(name) as? T

    override fun sessionPartId(): String? = sessionPartIdSupplier()

    override fun userSessionId(): String? = userSessionIdSupplier()

    override fun activeSessionIds(): SessionIdsSnapshot = activeSessionIdsSupplier()

    override fun userSessionProperties(): Map<String, String> = emptyMap()

    override val crashMarkerFile: File by lazy { File.createTempFile("crash_marker", "") }

    override val navigationTrackingService = FakeNavigationTrackingService()

    override val httpRequestInfoModifierChain: HttpRequestInfoModifierChain = HttpRequestInfoModifierChain(errorHandler)

    var networkSpanParent: NetworkSpanParent? = null

    var networkSpanParentDecision: (HttpRequestInfo) -> NetworkSpanParent = { NetworkSpanParent.USE_DEFAULT }

    override val networkSpanParents: NetworkSpanParents = object : NetworkSpanParents {
        override fun currentParent(): NetworkSpanParent? = networkSpanParent
        override fun appDecision(request: HttpRequestInfo): NetworkSpanParent = networkSpanParentDecision(request)
    }

    override fun registerSessionPartChangeListener(listener: SessionPartChangeListener) {
        sessionChangeListeners.add(listener)
    }

    override fun registerSessionPartEndListener(listener: SessionPartEndListener) {
        sessionEndListeners.add(listener)
    }
}
