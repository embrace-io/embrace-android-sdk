package io.embrace.android.embracesdk.internal.vitals

import androidx.annotation.WorkerThread

/**
 * Receives every rendered frame from [VitalsFrameMetricsListener], on the Vitals thread. A `fun interface` with primitive
 * parameters, so the per-frame call neither boxes nor allocates.
 */
internal fun interface FrameListener {

    /**
     * A frame was redrawn: [vsyncNanos] is its vsync — when it became visible to the user;
     * [frameDispatchNanos] is when the rendering engine first dispatched work to build it (its vsync less
     * the full time it took to produce — far before the vsync for a stuck frame); [jankNanos] is how
     * far it overran its budget; and [expectedFrames] is how many vsyncs it occupied (1 unless it was dropped).
     */
    @WorkerThread
    fun onFrame(vsyncNanos: Long, frameDispatchNanos: Long, jankNanos: Long, expectedFrames: Int)
}
