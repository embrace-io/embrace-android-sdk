package io.embrace.android.embracesdk.benchmark.state

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationTrackingService
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.arch.store.DeliveredAeiStore
import io.embrace.android.embracesdk.internal.arch.store.NetworkCaptureRuleStore
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParents
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import java.io.File

/**
 * The arguments a state data source reads, and nothing else: a state data source touches only the config, the clock, the
 * telemetry destination, the event bus and the active session part. Everything else fails loudly, so a benchmark never measures
 * a path it did not mean to.
 */
internal class BenchmarkInstrumentationArgs(
    override val configService: ConfigService,
    override val destination: TelemetryDestination,
    override val errorHandler: ErrorHandler,
    override val clock: Clock,
    override val telemetryService: InternalTelemetryService,
    override val eventBus: EventBus,
    private val sessionPartIdSource: () -> String?,
) : InstrumentationArgs {

    override val processStartTimeMs: Long = 0
    override val processIdentifier: String = StateBenchmarkHarness.PROCESS_IDENTIFIER
    override val versionChecker: VersionChecker = BuildVersionChecker

    override val processStateTracker: ProcessStateTracker get() = notUsed()
    override val systemInfo: SystemInfo get() = notUsed()
    override val httpRequestInfoModifierChain: HttpRequestInfoModifierChain get() = notUsed()
    override val networkSpanParents: NetworkSpanParents get() = notUsed()
    override val context: Context get() = notUsed()
    override val application: Application get() = notUsed()
    override val deliveredAeiStore: DeliveredAeiStore get() = notUsed()
    override val networkCaptureRuleStore: NetworkCaptureRuleStore get() = notUsed()
    override val serializer: PlatformSerializer get() = notUsed()
    override val uuidSource: UuidSource get() = notUsed()
    override val ordinalStore: OrdinalStore get() = notUsed()
    override val packageInfo: PackageInfo? get() = notUsed()
    override val crashMarkerFile: File get() = notUsed()
    override val sdkStorage: SdkStorage get() = notUsed()
    override val navigationTrackingService: NavigationTrackingService get() = notUsed()

    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = notUsed()

    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> = notUsed()

    override fun <T> systemService(name: String): T? = notUsed()

    override fun sessionPartId(): String? = sessionPartIdSource()

    override fun userSessionId(): String? = notUsed()

    override fun activeSessionIds(): SessionIdsSnapshot = notUsed()

    override fun userSessionProperties(): Map<String, String> = notUsed()

    override fun registerSessionPartChangeListener(listener: SessionPartChangeListener) {
    }

    override fun registerSessionPartEndListener(listener: SessionPartEndListener) {
    }

    private fun notUsed(): Nothing = error("Not used by the state benchmarks")
}
