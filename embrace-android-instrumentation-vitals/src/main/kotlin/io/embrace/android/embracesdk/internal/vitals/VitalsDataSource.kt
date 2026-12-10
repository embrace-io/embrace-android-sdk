package io.embrace.android.embracesdk.internal.vitals

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceImpl
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.navigation.ScreenAttributesSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentVitalsWriter
import io.embrace.android.embracesdk.internal.vitals.responsiveness.InteractionResponsivenessCapture
import io.embrace.android.embracesdk.internal.vitals.responsiveness.InteractionResponsivenessResult
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadRelay
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadResult
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadTracker
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessCapture
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessResult
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes

/**
 * Owns the OS plumbing for the smoothness vital: the frame-metrics listener and touch callback, both
 * feeding the single tracker. The tracker scopes a focal moment to a user interaction and reports
 * framerate quality over it.
 */
internal class VitalsDataSource(
    private val args: InstrumentationArgs,
) : DataSourceImpl(
    args = args,
    // Vitals emits a span per gesture and per navigation, so it needs a ceiling: an unlimited source would
    // exhaust the session's shared internal-span budget and starve other instrumentation. Reset per session part.
    limitStrategy = UpToLimitStrategy(args.configService.config.vitals::spanLimit),
    instrumentationName = "vitals_data_source",
),
    SessionPartEndListener,
    SessionPartChangeListener {

    private val versionChecker = args.versionChecker

    @Volatile
    private var foregroundSessionPart = false

    // Cumulative frame counts; each layer (session part, screen) reports the difference from its own start. Written only on the
    // vitals frame thread, read from any thread.
    @Volatile
    private var frameCounts = FrameCounts.ZERO

    @Volatile
    private var sessionPartStart = FrameCounts.ZERO

    @Volatile
    private var screenStart = FrameCounts.ZERO

    // Writes the frame counts for the screen being left.
    private val screenAttributesSource = ScreenAttributesSource { sink ->
        val now = frameCounts
        val counts = now - screenStart
        screenStart = now
        sink(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, counts.dropped)
        sink(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES, counts.expected)
    }

    // Extracts per-frame jank against the display's refresh interval.
    private val frameMetricsStrategy: FrameMetricsStrategy = FrameMetricsStrategy.create(
        refreshIntervalNanos = displayRefreshIntervalNanos(),
        jankHeuristicMultiplier = args.configService.config.vitals.jankHeuristicMultiplier,
        versionChecker = versionChecker,
    )

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                frameMetricsStrategy.onRefreshIntervalChanged(displayRefreshIntervalNanos())
            }
        }

        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
    }

    @Volatile
    private var focalTracker: FocalMomentTrackerImpl? = null

    @Volatile
    @VisibleForTesting
    internal var vitalsCollector: VitalsCollector? = null
        private set

    @Volatile
    private var screenVitalsWriter: ScreenVitalsWriter? = null

    @Volatile
    private var focalMomentVitalsWriter: FocalMomentVitalsWriter? = null

    // Records each reported focal moment as a span, from what every other handler wrote on its end.
    private val focalMomentSpanRecorder = EventHandler(::recordFocalMomentSpan)

    @Volatile
    private var smoothnessCapture: SmoothnessCapture? = null

    @Volatile
    private var responsivenessCapture: InteractionResponsivenessCapture? = null

    // held so the app-state listener can forward backgrounding into the screen load
    @Volatile
    private var screenLoadRelay: ScreenLoadRelay? = null

    // Counts every frame for the session part and screen frame counts.
    private val frameCountListener =
        FrameListener { _, _, jankNanos, _, expectedFrames -> countFrames(jankNanos > 0L, expectedFrames) }

    @Volatile
    @VisibleForTesting
    internal var vitalsScheduler: HandlerVitalsScheduler? = null
        private set

    @Volatile
    private var activityListener: VitalsActivityListener? = null

    private val processStateListener = object : ProcessStateListener {
        override fun onBackground() {
            screenLoadRelay?.onAppBackgrounded()
        }

        override fun onForeground() {}
    }

    override fun onDataCaptureEnabled() {
        startSessionPart()
        val vitalsScheduler = HandlerVitalsScheduler(args.errorHandler).apply { start() }
        this.vitalsScheduler = vitalsScheduler
        val handler = vitalsScheduler.handler

        // The budget comes from [refreshRate]; track refresh-rate changes to keep it live.
        args.systemService<DisplayManager>(Context.DISPLAY_SERVICE)
            ?.registerDisplayListener(displayListener, handler)

        val cfg = args.configService.config.vitals
        val responsivenessEnabled = args.configService.config.autoDataCapture.interactionResponsivenessCaptureEnabled
        val blockThresholdMs = cfg.interactionResponsivenessBlockThresholdMs
        val tracker = FocalMomentTrackerImpl(
            scheduler = vitalsScheduler,
            clock = clock,
            eventBus = args.eventBus,
            idleThresholdMs = cfg.smoothnessIdleThresholdMs,
            heldIdleThresholdMs = cfg.smoothnessHeldIdleThresholdMs,
            timeoutMs = cfg.smoothnessTimeoutMs,
            probeFactory = if (responsivenessEnabled) createProbeFactory(blockThresholdMs) else null,
        )
        focalTracker = tracker
        tracker.subscribe()

        val collector = VitalsCollector(args.eventBus)
        vitalsCollector = collector
        collector.subscribe()

        val screenVitals = ScreenVitalsWriter(args.eventBus, collector)
        screenVitalsWriter = screenVitals
        screenVitals.subscribe()

        val focalMomentVitals = FocalMomentVitalsWriter(args.eventBus, collector)
        focalMomentVitalsWriter = focalMomentVitals
        focalMomentVitals.subscribe()
        // last, so it reads every attribute written on the end
        args.eventBus.addHandler(FocalMomentEnd.KEY, Int.MAX_VALUE, focalMomentSpanRecorder)

        if (responsivenessEnabled) {
            val responsiveness = InteractionResponsivenessCapture(
                eventBus = args.eventBus,
                emit = ::emitInteractionResponsivenessResult,
                collector = collector,
                blockThresholdMs = blockThresholdMs,
                probeIntervalMs = MainThreadProbe.DEFAULT_PACE_MS,
                reportMs = cfg.interactionResponsivenessReportMs,
                tracker = tracker,
            )
            responsivenessCapture = responsiveness
            responsiveness.subscribe()
        }

        val smoothness = SmoothnessCapture(
            eventBus = args.eventBus,
            emit = ::emitSmoothnessResult,
            collector = collector,
            reportDroppedFramesPerSecond = cfg.smoothnessReportDroppedFramesPerSecond,
            tracker = tracker,
            jankHeuristicMultiplier = cfg.jankHeuristicMultiplier,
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
            frameListeners = arrayOf(tracker, collector, smoothness, screenLoad, frameCountListener),
            navSource = ActivityNavigationSource(screenLoad),
            frameMetricsHandler = handler,
            frameMetricsStrategy = frameMetricsStrategy,
            eventBus = args.eventBus,
            errorHandler = args.errorHandler,
            versionChecker = versionChecker,
        )
        activityListener = listener
        listener.subscribe()
        args.processStateTracker.addListener(processStateListener)
        args.navigationTrackingService.addScreenAttributesSource(screenAttributesSource)
    }

    override fun onDataCaptureDisabled() {
        activityListener?.close()
        activityListener = null
        args.systemService<DisplayManager>(Context.DISPLAY_SERVICE)?.unregisterDisplayListener(displayListener)
        screenLoadRelay?.close()
        smoothnessCapture?.close()
        responsivenessCapture?.close()
        args.eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentSpanRecorder)
        focalMomentVitalsWriter?.close()
        screenVitalsWriter?.close()
        vitalsCollector?.close()
        // posted ahead of the scheduler stopping, so it runs after any touch already queued for the Vitals thread
        focalTracker?.close()
        vitalsScheduler?.stop()
        vitalsScheduler = null
        focalTracker = null
        vitalsCollector = null
        screenVitalsWriter = null
        focalMomentVitalsWriter = null
        smoothnessCapture = null
        responsivenessCapture = null
        screenLoadRelay = null
    }

    override fun onPreSessionEnd() {
        if (!foregroundSessionPart) {
            return
        }
        val counts = frameCounts - sessionPartStart
        // not via captureTelemetry: that would count this against the span limit
        destination.addSessionPartAttribute(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, counts.dropped)
        destination.addSessionPartAttribute(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES, counts.expected)
    }

    override fun onPostSessionChange() {
        startSessionPart()
    }

    @WorkerThread
    @VisibleForTesting
    internal fun countFrames(dropped: Boolean, expectedFrames: Int) {
        frameCounts += FrameCounts.frame(dropped, expectedFrames)
    }

    // Decided when the part starts: by the time it ends, the process state may already reflect the next part.
    private fun startSessionPart() {
        sessionPartStart = frameCounts
        foregroundSessionPart = args.processStateTracker.getAppState() == ProcessState.Foreground
    }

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

    private fun emitSmoothnessResult(result: SmoothnessResult) {
        captureTelemetry {
            recordCompletedSpan(
                name = "smoothness",
                startTimeMs = result.startTimeMs,
                endTimeMs = result.startTimeMs + result.durationMs,
                type = EmbType.Performance.Smoothness,
                private = true,
                attributes = SchemaType.Smoothness(
                    outcome = result.outcome.name.lowercase(),
                    frameCount = result.frameCount,
                    normalizedDroppedFrames = result.normalizedDroppedFrames,
                    idleThresholdMs = result.idleThresholdMs,
                    heldIdleThresholdMs = result.heldIdleThresholdMs,
                    jankHeuristicMultiplier = result.jankHeuristicMultiplier,
                    worstGroupDroppedFrames = result.worstGroupDroppedFrames,
                    longestStuckMs = result.longestStuckMs,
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

    private fun emitInteractionResponsivenessResult(result: InteractionResponsivenessResult) {
        captureTelemetry {
            recordCompletedSpan(
                name = "interaction-responsiveness",
                startTimeMs = result.startTimeMs,
                endTimeMs = result.startTimeMs + result.durationMs,
                type = EmbType.Performance.InteractionResponsiveness,
                private = true,
                attributes = SchemaType.InteractionResponsiveness(
                    outcome = result.outcome.name.lowercase(),
                    dispatchDelayMs = result.dispatchDelayMs,
                    longestBlockMs = result.longestBlockMs,
                    totalBlockedMs = result.totalBlockedMs,
                    blockCount = result.blockCount,
                    blockThresholdMs = result.blockThresholdMs,
                    probeIntervalMs = result.probeIntervalMs,
                ).attributes(),
            )
        }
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

    internal fun displayRefreshIntervalNanos(): Long {
        val refreshRate = args.errorHandler.guardSdkCode(SdkErrorType.Ignored, NORMALIZED_REFRESH_RATE) {
            args.systemService<DisplayManager>(Context.DISPLAY_SERVICE)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
                ?.refreshRate
                ?: NORMALIZED_REFRESH_RATE
        }

        val rate = if (refreshRate > 0f) refreshRate else NORMALIZED_REFRESH_RATE
        return (NANOS_PER_SECOND / rate).toLong()
    }

    private companion object {
        /**
         * Our "normalized" refresh rate is locked at 60fps, we adjust all frame rates to this so 1 frame on a 30fps screen counts as
         * 2 frames and 1 frame on a 120fps display rate is considered 0.5 frames.
         */
        const val NORMALIZED_REFRESH_RATE = 60f
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
