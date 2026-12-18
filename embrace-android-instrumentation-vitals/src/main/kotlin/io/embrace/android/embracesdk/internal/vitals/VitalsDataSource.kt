package io.embrace.android.embracesdk.internal.vitals

import android.content.Context
import android.os.Looper
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceImpl
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentVitalsWriter
import io.embrace.android.embracesdk.internal.vitals.responsiveness.InteractionResponsivenessCapture
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadRelay
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadResult
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadTracker
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessCapture

/**
 * Owns the OS plumbing for the vitals, and records each reported focal moment and screen load as a span.
 */
internal class VitalsDataSource(
    private val args: InstrumentationArgs,
) : DataSourceImpl(
    args = args,
    // Vitals emits a span per reported focal moment and per navigation, so it needs a ceiling: an unlimited source would
    // exhaust the session's shared internal-span budget and starve other instrumentation. Reset per session part.
    limitStrategy = UpToLimitStrategy(args.configService.config.vitals::spanLimit),
    instrumentationName = "vitals_data_source",
),
    SessionPartEndListener,
    SessionPartChangeListener {

    // Created with the data source, not when capture is enabled, so the session part and screen writers can still read it while
    // capture is disabled.
    @VisibleForTesting
    internal val vitalsCollector = VitalsCollector(args.eventBus)

    private val sessionPartVitals = SessionPartVitalsWriter(
        collector = vitalsCollector,
        destination = destination,
        processStateTracker = args.processStateTracker,
        reportThresholds = SessionPartVitalsWriter.reportThresholds(
            config = args.configService.config.vitals,
            responsivenessEnabled = args.configService.config.autoDataCapture.interactionResponsivenessCaptureEnabled,
        ),
    )
    private val screenFrameCounts = ScreenFrameCountsSource(vitalsCollector)

    private val refreshRate = DisplayRefreshRateTracker(
        displayManager = args.systemService(Context.DISPLAY_SERVICE),
        errorHandler = args.errorHandler,
        jankHeuristicMultiplier = args.configService.config.vitals.jankHeuristicMultiplier,
        versionChecker = args.versionChecker,
    )

    @Volatile
    private var focalTracker: FocalMomentTrackerImpl? = null

    @Volatile
    private var screenVitalsWriter: ScreenVitalsWriter? = null

    @Volatile
    private var focalMomentVitalsWriter: FocalMomentVitalsWriter? = null

    // Records each reported focal moment as a span, with the attributes that other handlers set on its end.
    private val focalMomentSpanRecorder = EventHandler(::recordFocalMomentSpan)

    @Volatile
    private var smoothnessCapture: SmoothnessCapture? = null

    @Volatile
    private var responsivenessCapture: InteractionResponsivenessCapture? = null

    @Volatile
    private var screenLoadRelay: ScreenLoadRelay? = null

    @Volatile
    @VisibleForTesting
    internal var vitalsScheduler: HandlerVitalsScheduler? = null
        private set

    @Volatile
    private var activityListener: VitalsActivityListener? = null

    override fun onDataCaptureEnabled() {
        sessionPartVitals.onSessionPartStart()
        val vitalsScheduler = HandlerVitalsScheduler(args.errorHandler).apply { start() }
        this.vitalsScheduler = vitalsScheduler
        val handler = vitalsScheduler.handler

        // keeps the frame-metrics budget on the live refresh rate
        refreshRate.subscribe(handler)

        val cfg = args.configService.config.vitals
        val responsivenessEnabled = args.configService.config.autoDataCapture.interactionResponsivenessCaptureEnabled
        val tracker = FocalMomentTrackerImpl(
            scheduler = vitalsScheduler,
            clock = clock,
            eventBus = args.eventBus,
            idleThresholdMs = cfg.smoothnessIdleThresholdMs,
            heldIdleThresholdMs = cfg.smoothnessHeldIdleThresholdMs,
            timeoutMs = cfg.smoothnessTimeoutMs,
            probeFactory = if (responsivenessEnabled) createProbeFactory(cfg.interactionResponsivenessBlockThresholdMs) else null,
        )
        focalTracker = tracker
        tracker.subscribe()

        vitalsCollector.subscribe()

        val screenVitals = ScreenVitalsWriter(args.eventBus, vitalsCollector)
        screenVitalsWriter = screenVitals
        screenVitals.subscribe()

        val focalMomentVitals = FocalMomentVitalsWriter(args.eventBus, vitalsCollector)
        focalMomentVitalsWriter = focalMomentVitals
        focalMomentVitals.subscribe()
        // last, so it reads every attribute written on the end
        args.eventBus.addHandler(FocalMomentEnd.KEY, Int.MAX_VALUE, focalMomentSpanRecorder)

        if (responsivenessEnabled) {
            val responsiveness = InteractionResponsivenessCapture(
                eventBus = args.eventBus,
                collector = vitalsCollector,
                reportMs = cfg.interactionResponsivenessReportMs,
                tracker = tracker,
            )
            responsivenessCapture = responsiveness
            responsiveness.subscribe()
        }

        val smoothness = SmoothnessCapture(
            eventBus = args.eventBus,
            collector = vitalsCollector,
            reportDroppedFramesPerSecond = cfg.smoothnessReportDroppedFramesPerSecond,
            tracker = tracker,
        )
        smoothnessCapture = smoothness
        smoothness.subscribe()

        val screenLoad = ScreenLoadRelay(
            scheduler = vitalsScheduler,
            eventBus = args.eventBus,
            tracker = ScreenLoadTracker(
                scheduler = vitalsScheduler,
                clock = clock,
                emit = ::emitScreenLoadResult,
                idleThresholdMs = cfg.screenLoadIdleThresholdMs,
                timeoutMs = cfg.screenLoadTimeoutMs,
                navigationTimeoutMs = cfg.screenLoadNavTimeoutMs,
            ),
        )
        screenLoadRelay = screenLoad
        screenLoad.subscribe()

        val listener = VitalsActivityListener(
            navigationListener = screenLoad,
            // The focal moment tracker must be first, so a frame that ends a moment does so before anything counts it. The collector
            // comes next, so every capture sees the frame already counted.
            frameListeners = arrayOf(tracker, vitalsCollector, smoothness, screenLoad),
            navSource = ActivityNavigationSource(screenLoad),
            frameMetricsHandler = handler,
            frameMetricsStrategy = refreshRate.frameMetricsStrategy,
            eventBus = args.eventBus,
            errorHandler = args.errorHandler,
            versionChecker = args.versionChecker,
        )
        activityListener = listener
        listener.subscribe()
        // the relay interrupts a screen load when the app is backgrounded
        args.processStateTracker.addListener(screenLoad)
        args.navigationTrackingService.addScreenAttributesSource(screenFrameCounts)
    }

    override fun onDataCaptureDisabled() {
        activityListener?.close()
        activityListener = null
        refreshRate.close()
        screenLoadRelay?.close()
        smoothnessCapture?.close()
        responsivenessCapture?.close()
        args.eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentSpanRecorder)
        focalMomentVitalsWriter?.close()
        screenVitalsWriter?.close()
        vitalsCollector.close()
        // posted ahead of the scheduler stopping, so it runs after any touch already queued for the Vitals thread
        focalTracker?.close()
        vitalsScheduler?.stop()
        vitalsScheduler = null
        focalTracker = null
        screenVitalsWriter = null
        focalMomentVitalsWriter = null
        smoothnessCapture = null
        responsivenessCapture = null
        screenLoadRelay = null
    }

    override fun onPreSessionEnd() = sessionPartVitals.onSessionPartEnd()

    override fun onPostSessionChange() = sessionPartVitals.onSessionPartStart()

    @WorkerThread
    private fun recordFocalMomentSpan(end: FocalMomentEnd) {
        if (!end.reported) {
            return
        }
        captureTelemetry {
            recordCompletedSpan(
                name = "focal-moment",
                startTimeMs = end.startEpochMs,
                endTimeMs = end.startEpochMs + (end.endUptimeNanos - end.startUptimeNanos).nanosToMillis(),
                type = EmbType.Performance.FocalMoment,
                private = true,
                attributes = SchemaType.FocalMoment(
                    type = end.type.name.lowercase(),
                    outcome = end.outcome.name.lowercase(),
                    vitals = end.writtenAttributes(),
                ).attributes(),
            )
        }
    }

    private fun createProbeFactory(blockThresholdMs: Long): (MainThreadProbe.BlockCallback) -> MainThreadProbe = { onBlock ->
        MainThreadProbe(
            looper = Looper.getMainLooper(),
            blockThresholdMs = blockThresholdMs,
            onBlock = onBlock,
            errorHandler = args.errorHandler,
        )
    }

    private fun emitScreenLoadResult(result: ScreenLoadResult) {
        if (!args.configService.config.autoDataCapture.screenLoadCaptureEnabled) {
            return
        }

        captureTelemetry {
            recordCompletedSpan(
                name = "screen-load",
                startTimeMs = result.startTimeMs,
                endTimeMs = result.startTimeMs + result.durationMs,
                type = EmbType.Performance.ScreenLoad,
                private = true,
                attributes = SchemaType.ScreenLoad(
                    screenName = result.screenName,
                    outcome = result.outcome.value,
                    navStartDelayMs = result.navStartDelayMs,
                    navDurationMs = result.navDurationMs,
                    firstFrameDurationMs = result.firstFrameDurationMs,
                    idleThresholdMs = result.idleThresholdMs,
                    timeoutMs = result.timeoutMs,
                    navTimeoutMs = result.navTimeoutMs,
                ).attributes(),
            )
        }
    }
}
