package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.vitals.util.Histogram

/**
 * The vitals counted by [VitalsCollector] over a period, from [VitalsCollector.totalsSince]: the counts, and the maximums sampled
 * since the period's start snapshot. A maximum is 0 when nothing was sampled, or when its stamp was evicted or never taken.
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
    /** The most 60fps reference frames one janky frame group dropped. */
    val worstWindowDroppedFrames: Int,
    /** The longest run of consecutive janky frames, in ms of wall time. */
    val longestStuckMs: Int,
    /** The longest main-thread block, in ms. */
    val longestBlockMs: Int,
    /** The longest dispatch delay of a touch-down that opened a focal moment, in ms. */
    val longestDispatchDelayMs: Int,
) : AbstractVitalsCounts() {

    override fun appendFields(builder: StringBuilder) {
        super.appendFields(builder)
        builder.append(", worstWindowDroppedFrames=").append(worstWindowDroppedFrames)
            .append(", longestStuckMs=").append(longestStuckMs)
            .append(", longestBlockMs=").append(longestBlockMs)
            .append(", longestDispatchDelayMs=").append(longestDispatchDelayMs)
    }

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
