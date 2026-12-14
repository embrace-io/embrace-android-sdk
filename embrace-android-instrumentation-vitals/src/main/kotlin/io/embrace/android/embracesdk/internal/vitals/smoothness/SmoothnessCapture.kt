package io.embrace.android.embracesdk.internal.vitals.smoothness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker

/**
 * Marks a focal moment for report once a group of its janky frames drops at least [reportDroppedFramesPerSecond] 60fps reference
 * frames, as counted by the [collector]. A moment is back-dated to the start of any janky frame group that was already in progress
 * when it opened.
 *
 * Frames must reach it after the [tracker], so that a frame which ends a focal moment does so first and the tracker ignores what
 * this gate then does, and after the [collector], so that the collector has already counted each frame. Everything runs on the
 * Vitals thread.
 */
internal class SmoothnessCapture(
    private val collector: VitalsCollector,
    private val reportDroppedFramesPerSecond: Int,
    private val tracker: FocalMomentTracker,
) : FrameListener {

    @WorkerThread
    override fun onFrame(
        vsyncNanos: Long,
        frameDispatchNanos: Long,
        jankNanos: Long,
        stuckNanos: Long,
        expectedFrames: Int,
    ) {
        if (jankNanos <= 0L) {
            return
        }
        // Both do nothing unless a moment is open, and marking is idempotent. A group already in progress when the moment opened
        // counts in full, so the moment starts with it.
        tracker.backdateTo(collector.groupStartNanos)
        if (collector.groupDroppedFrames >= reportDroppedFramesPerSecond) {
            tracker.markForReport()
        }
    }
}
