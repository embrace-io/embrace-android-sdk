package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.vitals.util.Histogram

/**
 * The vitals counted by [VitalsCollector] over a period, from [VitalsCollector.totalsSince].
 */
internal class VitalsTotals(
    override val frameCount: Long,
    override val expectedFrames: Long,
    override val droppedFrames: Long,
    override val jankNanos: Long,
    override val totalBlockedMs: Long,
    override val blockCount: Long,
    override val settledMoments: Long,
    override val interruptedMoments: Long,
    override val timeoutMoments: Long,
    override val successfulMoments: Long,
    override val focalDurationMs: Long,
    override val focalJankNanos: Long,
    override val focalMomentDurations: Histogram,
) : AbstractVitalsCounts() {

    /**
     * [jankNanos] in 60fps reference frames.
     */
    val normalizedDroppedFrames: Double get() = jankNanos / REFERENCE_FRAME_NANOS

    /**
     * [focalJankNanos] in 60fps reference frames.
     */
    val focalNormalizedDroppedFrames: Double get() = focalJankNanos / REFERENCE_FRAME_NANOS

    companion object {
        /**
         * A 60fps reference frame in nanoseconds; jank is normalized to this.
         */
        const val REFERENCE_FRAME_NANOS: Double = 1_000_000_000.0 / 60.0
    }
}
