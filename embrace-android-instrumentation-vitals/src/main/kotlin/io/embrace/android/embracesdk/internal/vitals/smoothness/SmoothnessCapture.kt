package io.embrace.android.embracesdk.internal.vitals.smoothness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker

/**
 * Captures the smoothness of each focal moment: every frame's jank between the moment's start and end events, normalized to a
 * 60fps reference frame, and the moment's worst janky frame group and longest stuck run from the [collector]. A moment whose worst
 * group drops at least [reportDroppedFramesPerSecond] frames is marked for report on the [tracker]; only a reported moment that
 * rendered frames emits a [SmoothnessResult], with the tracker's settle thresholds.
 *
 * Frames must reach it after the [tracker], so that a frame which ends a focal moment does so before it could be counted, and after
 * the [collector], so that the collector has already counted each frame. Everything runs on the Vitals thread.
 */
internal class SmoothnessCapture(
    private val eventBus: EventBus,
    private val emit: (SmoothnessResult) -> Unit,
    private val collector: VitalsCollector,
    private val reportDroppedFramesPerSecond: Int,
    private val tracker: FocalMomentTracker,
    private val jankHeuristicMultiplier: Double = DEFAULT_JANK_HEURISTIC_MULTIPLIER,
) : FrameListener, AutoCloseable {

    private var open = false
    private var marked = false
    private var frameCount = 0
    private var normalizedDroppedFrames = 0.0

    // The open moment's stamps on the collector's maximums, each read once when it ends.
    private var worstGroupStamp = 0L
    private var longestStuckStamp = 0L

    private val focalMomentStartHandler = EventHandler<FocalMomentStart> {
        open = true
        marked = false
        frameCount = 0
        normalizedDroppedFrames = 0.0
        worstGroupStamp = collector.groupDroppedFramesMax.stamp()
        longestStuckStamp = collector.stuckRunMs.stamp()
    }
    private val focalMomentEndHandler = EventHandler(::onFocalMomentEnd)

    /**
     * Starts handling focal moment start and end events.
     */
    fun subscribe() {
        eventBus.addHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.addHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    /**
     * Stops handling focal moment events, freeing an open moment's stamps.
     */
    override fun close() {
        eventBus.removeHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
        if (open) {
            open = false
            collector.groupDroppedFramesMax.takeMax(worstGroupStamp)
            collector.stuckRunMs.takeMax(longestStuckStamp)
        }
    }

    @WorkerThread
    override fun onFrame(
        vsyncNanos: Long,
        frameDispatchNanos: Long,
        jankNanos: Long,
        stuckNanos: Long,
        expectedFrames: Int,
    ) {
        if (!open) {
            return
        }
        frameCount++
        normalizedDroppedFrames += jankNanos.toDouble() / REFERENCE_FRAME_NANOS
        if (jankNanos > 0L) {
            // a group already in progress when the moment opened counts in full, so the moment starts with it
            tracker.backdateTo(collector.groupStartNanos)
            if (!marked && collector.groupDroppedFrames >= reportDroppedFramesPerSecond) {
                marked = true
                tracker.markForReport()
            }
        }
    }

    @WorkerThread
    private fun onFocalMomentEnd(end: FocalMomentEnd) {
        open = false
        // read on every end, reported or not, as reading frees the stamps
        val worstGroupDroppedFrames = collector.groupDroppedFramesMax.takeMax(worstGroupStamp)
        val longestStuckMs = collector.stuckRunMs.takeMax(longestStuckStamp)
        if (!end.reported || frameCount == 0) {
            // Not worth reporting, or no frames rendered: nothing to report.
            return
        }
        emit(
            SmoothnessResult(
                outcome = end.outcome,
                startTimeMs = end.startEpochMs,
                durationMs = (end.endUptimeNanos - end.startUptimeNanos).nanosToMillis(),
                frameCount = frameCount,
                normalizedDroppedFrames = normalizedDroppedFrames,
                idleThresholdMs = tracker.idleThresholdMs,
                heldIdleThresholdMs = tracker.heldIdleThresholdMs,
                jankHeuristicMultiplier = jankHeuristicMultiplier,
                // 0 when nothing was janky; an evicted stamp reads -1, which is reported as none too
                worstGroupDroppedFrames = worstGroupDroppedFrames.coerceAtLeast(0),
                longestStuckMs = longestStuckMs.coerceAtLeast(0),
            ),
        )
    }

    internal companion object {
        /**
         * A 60fps reference frame in nanoseconds; all jank is normalized to this.
         */
        private const val REFERENCE_FRAME_NANOS = 1_000_000_000.0 / 60.0

        /**
         * A frame counts as janky once it runs this many times past its deadline; matches JankStats' default.
         */
        const val DEFAULT_JANK_HEURISTIC_MULTIPLIER = 2.0
    }
}
