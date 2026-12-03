package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.vitals.util.Histogram

/**
 * The vitals [VitalsCollector] counts: cumulative at one point in time in a [VitalsSnapshot], or over a period in [VitalsTotals].
 */
internal abstract class AbstractVitalsCounts {

    /** Every frame rendered. */
    abstract val frameCount: Long

    /** The vsyncs those frames occupied: 1 per on-time frame, more for one that was dropped. */
    abstract val expectedFrames: Long

    /** The vsyncs a janky frame occupied besides the one it appeared on. */
    abstract val droppedFrames: Long

    /** How far janky frames overran their budget, in total. */
    abstract val jankNanos: Long

    /** The main thread's blocked time, as reported by MainThreadBlock events. */
    abstract val totalBlockedMs: Long

    /** The main-thread blocks reported by MainThreadBlock events. */
    abstract val blockCount: Long

    /** The focal moments that ended settled. */
    abstract val settledMoments: Long

    /** The focal moments that were interrupted before settling. */
    abstract val interruptedMoments: Long

    /** The focal moments that timed out without settling. */
    abstract val timeoutMoments: Long

    /** The focal moments, of every outcome, that no vital marked for report. */
    abstract val successfulMoments: Long

    /** The focal moments' total duration. */
    abstract val focalDurationMs: Long

    /** The jank of the frames rendered while a focal moment was open. */
    abstract val focalJankNanos: Long

    /** The focal moments that ended, by duration: up to 250, 500, 1000, 2500 and 5000 ms, and over 5000 ms. */
    abstract val focalMomentDurations: Histogram

    override fun toString(): String = buildString {
        append(javaClass.simpleName).append('(')
        appendFields(this)
        append(')')
    }

    /**
     * Appends every field as `name=value`, comma-separated, for [toString].
     */
    protected open fun appendFields(builder: StringBuilder) {
        builder.append("frameCount=").append(frameCount)
            .append(", expectedFrames=").append(expectedFrames)
            .append(", droppedFrames=").append(droppedFrames)
            .append(", jankNanos=").append(jankNanos)
            .append(", totalBlockedMs=").append(totalBlockedMs)
            .append(", blockCount=").append(blockCount)
            .append(", settledMoments=").append(settledMoments)
            .append(", interruptedMoments=").append(interruptedMoments)
            .append(", timeoutMoments=").append(timeoutMoments)
            .append(", successfulMoments=").append(successfulMoments)
            .append(", focalDurationMs=").append(focalDurationMs)
            .append(", focalJankNanos=").append(focalJankNanos)
            .append(", focalMomentDurations=").append(focalMomentDurations)
    }
}
