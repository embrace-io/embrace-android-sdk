package io.embrace.android.embracesdk.internal.vitals.smoothness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker

/**
 * The smoothness gate: marks a focal moment for report on the [tracker] once one group of its janky frames drops at least
 * [reportDroppedFramesPerSecond] 60fps reference frames, as the [collector] counts them. A janky frame in a group already in progress
 * when the moment opened back-dates the moment to the group's start, so the moment covers all the jank its worst group counts. It
 * reports nothing itself: a reported moment's vitals come from the collector.
 *
 * Frames must reach it after the [tracker], so that a frame which ends a focal moment does so before it could be counted, and after
 * the [collector], so that the collector has already counted each frame. Everything runs on the Vitals thread.
 */
internal class SmoothnessCapture(
    private val eventBus: EventBus,
    private val collector: VitalsCollector,
    private val reportDroppedFramesPerSecond: Int,
    private val tracker: FocalMomentTracker,
) : FrameListener, AutoCloseable {

    private var open = false
    private var marked = false

    private val focalMomentStartHandler = EventHandler<FocalMomentStart> {
        open = true
        marked = false
    }
    private val focalMomentEndHandler = EventHandler<FocalMomentEnd> { open = false }

    /**
     * Starts handling focal moment start and end events.
     */
    fun subscribe() {
        eventBus.addHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.addHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    /**
     * Stops handling focal moment events.
     */
    override fun close() {
        eventBus.removeHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    @WorkerThread
    override fun onFrame(
        vsyncNanos: Long,
        frameDispatchNanos: Long,
        jankNanos: Long,
        stuckNanos: Long,
        expectedFrames: Int,
    ) {
        if (!open || jankNanos <= 0L) {
            return
        }
        // a group already in progress when the moment opened counts in full, so the moment starts with it
        tracker.backdateTo(collector.groupStartNanos)
        if (!marked && collector.groupDroppedFrames >= reportDroppedFramesPerSecond) {
            marked = true
            tracker.markForReport()
        }
    }
}
