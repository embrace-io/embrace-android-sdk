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
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import java.io.File

/**
 * What a benchmark's state data sources are given: the real destination, configuration, clock, event bus, error handler and
 * telemetry service, and a session part that is always in progress. Nothing else is reached by what the benchmarks measure, so
 * the rest refuses to be read.
 */
internal class BenchmarkInstrumentationArgs(
    override val destination: TelemetryDestination,
    override val configService: ConfigService,
    override val clock: Clock,
    override val eventBus: EventBus,
    override val errorHandler: ErrorHandler,
    override val telemetryService: InternalTelemetryService,
) : InstrumentationArgs {

    override val processStartTimeMs: Long = 0
    override val processIdentifier: String = "benchmark-process"

    override fun sessionPartId(): String = "benchmark-part"

    override val processStateTracker: ProcessStateTracker get() = unused()
    override val versionChecker: VersionChecker get() = unused()
    override val systemInfo: SystemInfo get() = unused()
    override val httpRequestInfoModifierChain: HttpRequestInfoModifierChain get() = unused()
    override val networkSpanParents: NetworkSpanParents get() = unused()
    override val context: Context get() = unused()
    override val application: Application get() = unused()
    override val deliveredAeiStore: DeliveredAeiStore get() = unused()
    override val networkCaptureRuleStore: NetworkCaptureRuleStore get() = unused()
    override val serializer: PlatformSerializer get() = unused()
    override val uuidSource: UuidSource get() = unused()
    override val ordinalStore: OrdinalStore get() = unused()
    override val packageInfo: PackageInfo get() = unused()
    override val crashMarkerFile: File get() = unused()
    override val sdkStorage: SdkStorage get() = unused()
    override val navigationTrackingService: NavigationTrackingService get() = unused()

    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = unused()
    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> = unused()
    override fun <T> systemService(name: String): T = unused()
    override fun userSessionId(): String = unused()
    override fun activeSessionIds(): SessionIdsSnapshot = unused()
    override fun userSessionProperties(): Map<String, String> = unused()
    override fun registerSessionPartChangeListener(listener: SessionPartChangeListener): Unit = unused()
    override fun registerSessionPartEndListener(listener: SessionPartEndListener): Unit = unused()

    private fun unused(): Nothing = throw UnsupportedOperationException("not reached by the benchmarks of state capture")
}
