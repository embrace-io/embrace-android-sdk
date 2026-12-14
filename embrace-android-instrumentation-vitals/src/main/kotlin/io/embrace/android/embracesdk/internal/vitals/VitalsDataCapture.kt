package io.embrace.android.embracesdk.internal.vitals

import android.os.Looper
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentVitalsWriter
import io.embrace.android.embracesdk.internal.vitals.responsiveness.InteractionResponsivenessCapture
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadRelay
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadResult
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadTracker
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessCapture

/**
 * The parts of [VitalsDataSource] that only run while data capture is enabled. It's built when capture is enabled and closed when
 * it's disabled.
 */
internal class VitalsDataCapture(
    private val args: InstrumentationArgs,
    private val collector: VitalsCollector,
    private val refreshRate: DisplayRefreshRateTracker,
    private val focalMomentSpanRecorder: EventHandler<FocalMomentEnd>,
    emitScreenLoadResult: (ScreenLoadResult) -> Unit,
) : AutoCloseable {

    /**
     * The Vitals thread, which every part here runs on.
     */
    val scheduler: HandlerVitalsScheduler

    private val tracker: FocalMomentTrackerImpl
    private val screenVitals: ScreenVitalsWriter
    private val focalMomentVitals: FocalMomentVitalsWriter
    private val responsiveness: InteractionResponsivenessCapture?
    private val screenLoad: ScreenLoadRelay
    private val activityListener: VitalsActivityListener

    init {
        val cfg = args.configService.config.vitals
        val responsivenessEnabled = args.configService.config.autoDataCapture.interactionResponsivenessCaptureEnabled
        scheduler = HandlerVitalsScheduler(args.errorHandler)
        try {
            tracker = FocalMomentTrackerImpl(
                scheduler = scheduler,
                clock = args.clock,
                eventBus = args.eventBus,
                idleThresholdMs = cfg.smoothnessIdleThresholdMs,
                heldIdleThresholdMs = cfg.smoothnessHeldIdleThresholdMs,
                timeoutMs = cfg.smoothnessTimeoutMs,
                probeFactory = if (responsivenessEnabled) createProbeFactory(cfg.interactionResponsivenessBlockThresholdMs) else null,
            )
            screenVitals = ScreenVitalsWriter(args.eventBus, collector)
            focalMomentVitals = FocalMomentVitalsWriter(args.eventBus, collector)
            responsiveness = if (responsivenessEnabled) {
                InteractionResponsivenessCapture(
                    eventBus = args.eventBus,
                    collector = collector,
                    reportMs = cfg.interactionResponsivenessReportMs,
                    tracker = tracker,
                )
            } else {
                null
            }
            val smoothness = SmoothnessCapture(
                collector = collector,
                reportDroppedFramesPerSecond = cfg.smoothnessReportDroppedFramesPerSecond,
                tracker = tracker,
            )
            screenLoad = ScreenLoadRelay(
                scheduler = scheduler,
                eventBus = args.eventBus,
                tracker = ScreenLoadTracker(
                    scheduler = scheduler,
                    clock = args.clock,
                    emit = emitScreenLoadResult,
                    idleThresholdMs = cfg.screenLoadIdleThresholdMs,
                    timeoutMs = cfg.screenLoadTimeoutMs,
                    navigationTimeoutMs = cfg.screenLoadNavTimeoutMs,
                ),
            )
            activityListener = VitalsActivityListener(
                navigationListener = screenLoad,
                // The focal moment tracker must be first, so a frame that ends a moment does so before anything counts it. The collector
                // comes next, so every capture sees the frame already counted.
                frameListeners = arrayOf(tracker, collector, smoothness, screenLoad),
                navSource = ActivityNavigationSource(screenLoad),
                frameMetricsHandler = scheduler.handler,
                frameMetricsStrategy = refreshRate.frameMetricsStrategy,
                eventBus = args.eventBus,
                errorHandler = args.errorHandler,
                versionChecker = args.versionChecker,
            )
        } catch (e: Throwable) {
            // a capture that fails to build is never returned, so nothing else can close it and stop its thread
            scheduler.stop()
            throw e
        }
    }

    /**
     * Starts every part handling its events.
     */
    fun subscribe() {
        // keeps the frame-metrics budget on the live refresh rate
        refreshRate.subscribe(scheduler.handler)
        tracker.subscribe()
        collector.subscribe()
        screenVitals.subscribe()
        focalMomentVitals.subscribe()
        // last, so it reads every attribute written on the end
        args.eventBus.addHandler(FocalMomentEnd.KEY, Int.MAX_VALUE, focalMomentSpanRecorder)
        responsiveness?.subscribe()
        screenLoad.subscribe()
        activityListener.subscribe()
        // the relay interrupts a screen load when the app is backgrounded
        args.processStateTracker.addListener(screenLoad)
    }

    /**
     * Stops every part, then the Vitals thread.
     */
    override fun close() {
        activityListener.close()
        refreshRate.close()
        screenLoad.close()
        responsiveness?.close()
        args.eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentSpanRecorder)
        focalMomentVitals.close()
        screenVitals.close()
        collector.close()
        // posted ahead of the scheduler stopping, so it runs after any touch already queued for the Vitals thread
        tracker.close()
        scheduler.stop()
    }

    private fun createProbeFactory(blockThresholdMs: Long): (MainThreadProbe.BlockCallback) -> MainThreadProbe = { onBlock ->
        MainThreadProbe(
            looper = Looper.getMainLooper(),
            blockThresholdMs = blockThresholdMs,
            onBlock = onBlock,
            errorHandler = args.errorHandler,
        )
    }
}
