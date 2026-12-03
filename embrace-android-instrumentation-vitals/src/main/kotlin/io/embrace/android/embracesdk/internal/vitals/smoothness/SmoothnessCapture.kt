package io.embrace.android.embracesdk.internal.vitals.smoothness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl

/**
 * Captures the smoothness of each focal moment: every frame's jank between the moment's start and end events, normalized to a
 * 60fps reference frame, emitted as a [SmoothnessResult] when it ends. A focal moment that rendered no frames emits nothing.
 *
 * Frames must reach it after the [FocalMomentTrackerImpl], so that a frame which ends a focal moment does so before it could be
 * counted. Everything runs on the Vitals thread.
 */
internal class SmoothnessCapture(
    private val eventBus: EventBus,
    private val emit: (SmoothnessResult) -> Unit,
    private val idleThresholdMs: Long = FocalMomentTrackerImpl.DEFAULT_IDLE_THRESHOLD_MS,
    private val heldIdleThresholdMs: Long = FocalMomentTrackerImpl.DEFAULT_HELD_IDLE_THRESHOLD_MS,
    private val jankHeuristicMultiplier: Double = DEFAULT_JANK_HEURISTIC_MULTIPLIER,
) : FrameListener {

    private var open = false
    private var frameCount = 0
    private var normalizedDroppedFrames = 0.0

    private val focalMomentStartHandler = EventHandler<FocalMomentStart> {
        open = true
        frameCount = 0
        normalizedDroppedFrames = 0.0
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
     * Stops handling focal moment events.
     */
    fun close() {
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
        if (open) {
            frameCount++
            normalizedDroppedFrames += jankNanos.toDouble() / REFERENCE_FRAME_NANOS
        }
    }

    @WorkerThread
    private fun onFocalMomentEnd(end: FocalMomentEnd) {
        open = false
        if (frameCount == 0) {
            // No frames rendered: nothing to report.
            return
        }
        emit(
            SmoothnessResult(
                outcome = end.outcome,
                startTimeMs = end.startEpochMs,
                durationMs = (end.endUptimeNanos - end.startUptimeNanos).nanosToMillis(),
                frameCount = frameCount,
                normalizedDroppedFrames = normalizedDroppedFrames,
                idleThresholdMs = idleThresholdMs,
                heldIdleThresholdMs = heldIdleThresholdMs,
                jankHeuristicMultiplier = jankHeuristicMultiplier,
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
