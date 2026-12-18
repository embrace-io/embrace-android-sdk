package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.vitals.util.Counters
import io.embrace.android.embracesdk.internal.vitals.util.MutableCounters

/**
 * The vitals that [VitalsCollector] counts, either cumulative at one point in time in a [VitalsSnapshot] or over a period in
 * [VitalsTotals].
 */
@JvmInline
internal value class VitalsCounts private constructor(private val values: Counters) {

    /**
     * The vsyncs the rendered frames occupied, which is 1 per on-time frame and more for a dropped one.
     */
    val expectedFrames: Long get() = values[EXPECTED_FRAMES]

    /** The vsyncs a janky frame occupied besides the one it appeared on. */
    val droppedFrames: Long get() = values[DROPPED_FRAMES]

    /** How far janky frames overran their budget, in total. */
    val jankNanos: Long get() = values[JANK_NANOS]

    /** The main thread's blocked time, as reported by MainThreadBlock events. */
    val totalBlockedMs: Long get() = values[TOTAL_BLOCKED_MS]

    /** The main-thread blocks reported by MainThreadBlock events. */
    val blockCount: Long get() = values[BLOCK_COUNT]

    /** The focal moments that ended settled. */
    val settledMoments: Long get() = values[SETTLED_MOMENTS]

    /** The focal moments that were interrupted before settling. */
    val interruptedMoments: Long get() = values[INTERRUPTED_MOMENTS]

    /** The focal moments that timed out without settling. */
    val timeoutMoments: Long get() = values[TIMEOUT_MOMENTS]

    /** The focal moments, of every outcome, that no vital marked for report. */
    val successfulMoments: Long get() = values[SUCCESSFUL_MOMENTS]

    /** The focal moments' total duration. */
    val focalDurationMs: Long get() = values[FOCAL_DURATION_MS]

    /** The jank of the frames rendered while a focal moment was open. */
    val focalJankNanos: Long get() = values[FOCAL_JANK_NANOS]

    /** Whether any of the [focalMomentDurations] counts isn't 0. */
    val hasFocalMomentDurations: Boolean get() = !values.allZero(DURATIONS_UP_TO_250_MS, SIZE)

    /**
     * The focal moments that ended, by duration, as comma-delimited counts: up to 250, 500, 1000, 2500 and 5000 ms, and over
     * 5000 ms.
     */
    fun focalMomentDurations(): String = values.joinToString(DURATIONS_UP_TO_250_MS, SIZE)

    /**
     * Appends every count as `name=value`, comma-separated, for the `toString` of what holds them.
     */
    fun appendTo(builder: StringBuilder) {
        builder.append("expectedFrames=").append(expectedFrames)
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
            .append(", focalMomentDurations=").append(focalMomentDurations())
    }

    /**
     * The counts that [VitalsCollector] adds to as it counts frames, blocks and focal moments, guarded by its owner.
     */
    @JvmInline
    value class Mutable private constructor(private val values: MutableCounters) {

        constructor() : this(MutableCounters(SIZE))

        /**
         * Counts a frame that occupied [expectedFrames] vsyncs and overran its budget by [jankNanos]. A janky frame drops every vsync
         * but the one it appeared on, and its jank is also focal when [focal].
         */
        fun addFrame(expectedFrames: Int, jankNanos: Long, focal: Boolean) {
            val expected = expectedFrames.coerceAtLeast(1).toLong()
            values.add(EXPECTED_FRAMES, expected)
            if (jankNanos > 0L) {
                values.add(DROPPED_FRAMES, expected - 1L)
                values.add(JANK_NANOS, jankNanos)
                if (focal) {
                    values.add(FOCAL_JANK_NANOS, jankNanos)
                }
            }
        }

        /**
         * Counts a main-thread block of [durationMs].
         */
        fun addBlock(durationMs: Long) {
            values.add(TOTAL_BLOCKED_MS, durationMs)
            values.add(BLOCK_COUNT, 1L)
        }

        /**
         * Counts a focal moment that ended with [outcome] after [durationMs], as successful unless it was [reported].
         */
        fun addMoment(outcome: FocalOutcome, reported: Boolean, durationMs: Long) {
            val outcomeIndex = when (outcome) {
                FocalOutcome.Settled -> SETTLED_MOMENTS
                FocalOutcome.Interrupted -> INTERRUPTED_MOMENTS
                FocalOutcome.Timeout -> TIMEOUT_MOMENTS
            }
            values.add(outcomeIndex, 1L)
            if (!reported) {
                values.add(SUCCESSFUL_MOMENTS, 1L)
            }
            values.add(FOCAL_DURATION_MS, durationMs)
            values.add(durationBucket(durationMs), 1L)
        }

        /**
         * The dropped and expected frames counted so far, packed into one value.
         */
        fun frameCounts(): FrameCounts = FrameCounts(values[DROPPED_FRAMES], values[EXPECTED_FRAMES])

        /**
         * The counts now, which later additions don't change.
         */
        fun copy(): VitalsCounts = VitalsCounts(values.copy())

        /**
         * The counts added since [start] was copied.
         */
        operator fun minus(start: VitalsCounts): VitalsCounts = VitalsCounts(values - start.values)

        // The bucket that a focal moment's duration counts in, which is the first whose upper edge it doesn't exceed.
        private fun durationBucket(durationMs: Long): Int = when {
            durationMs <= 250L -> DURATIONS_UP_TO_250_MS
            durationMs <= 500L -> DURATIONS_UP_TO_500_MS
            durationMs <= 1_000L -> DURATIONS_UP_TO_1000_MS
            durationMs <= 2_500L -> DURATIONS_UP_TO_2500_MS
            durationMs <= 5_000L -> DURATIONS_UP_TO_5000_MS
            else -> DURATIONS_OVER_5000_MS
        }
    }

    private companion object {
        // Each count's index in values.
        const val EXPECTED_FRAMES = 0
        const val DROPPED_FRAMES = 1
        const val JANK_NANOS = 2
        const val TOTAL_BLOCKED_MS = 3
        const val BLOCK_COUNT = 4
        const val SETTLED_MOMENTS = 5
        const val INTERRUPTED_MOMENTS = 6
        const val TIMEOUT_MOMENTS = 7
        const val SUCCESSFUL_MOMENTS = 8
        const val FOCAL_DURATION_MS = 9
        const val FOCAL_JANK_NANOS = 10

        // The focal moment durations by bucket, which are the last counts, from DURATIONS_UP_TO_250_MS up to SIZE.
        const val DURATIONS_UP_TO_250_MS = 11
        const val DURATIONS_UP_TO_500_MS = 12
        const val DURATIONS_UP_TO_1000_MS = 13
        const val DURATIONS_UP_TO_2500_MS = 14
        const val DURATIONS_UP_TO_5000_MS = 15
        const val DURATIONS_OVER_5000_MS = 16

        // How many counts there are.
        const val SIZE = 17
    }
}

/**
 * The vitals counted by [VitalsCollector] over a period, from [VitalsCollector.totalsSince], including the maximums sampled since the
 * period started. A maximum is 0 when nothing was sampled, or when its stamp was evicted or never taken.
 */
internal class VitalsTotals(
    /** The counts over the period. */
    val counts: VitalsCounts,
    /** The most 60fps reference frames one janky frame group dropped. */
    val worstWindowDroppedFrames: Int,
    /** The longest run of consecutive janky frames, in ms of wall time. */
    val longestStuckMs: Int,
    /** The longest main-thread block, in ms. */
    val longestBlockMs: Int,
    /** The longest dispatch delay of a touch-down that opened a focal moment, in ms. */
    val longestDispatchDelayMs: Int,
) {

    /**
     * The [counts]' jank in 60fps reference frames.
     */
    val normalizedDroppedFrames: Double get() = counts.jankNanos / REFERENCE_FRAME_NANOS

    /**
     * The [counts]' focal jank in 60fps reference frames.
     */
    val focalNormalizedDroppedFrames: Double get() = counts.focalJankNanos / REFERENCE_FRAME_NANOS

    override fun toString(): String = buildString {
        append("VitalsTotals(")
        counts.appendTo(this)
        append(", worstWindowDroppedFrames=").append(worstWindowDroppedFrames)
            .append(", longestStuckMs=").append(longestStuckMs)
            .append(", longestBlockMs=").append(longestBlockMs)
            .append(", longestDispatchDelayMs=").append(longestDispatchDelayMs)
        append(')')
    }

    companion object {
        /**
         * A 60fps reference frame in nanoseconds, which jank is normalized to.
         */
        const val REFERENCE_FRAME_NANOS: Double = 1_000_000_000.0 / 60.0
    }
}

/**
 * The cumulative counts of [VitalsCollector] at one point in time, for the start of a period whose totals are read with
 * [VitalsCollector.totalsSince].
 *
 * A snapshot taken with [VitalsCollector.snapshot] also holds a stamp on each of the collector's maximums, taken with the totals,
 * so [VitalsCollector.totalsSince] can read the maximums since the start with the totals. Each stamp holds a slot until it is read,
 * so a start snapshot must end with exactly one [VitalsCollector.totalsSince] or [VitalsCollector.release], even if its values are
 * unused, as reading one twice can free another holder's slot. Those from [VitalsCollector.snapshotTotalsOnly] hold [NO_STAMP], which
 * reads as nothing and frees nothing.
 */
internal class VitalsSnapshot(
    // Not a data class, as a stamp is a handle on a slot rather than a value, so copying a snapshot or comparing two would be
    // meaningless.

    /** The counts when the snapshot was taken. */
    val counts: VitalsCounts,
    // Stamps on VitalsCollector.groupDroppedFramesMax, stuckRunMs, blockMs and dispatchDelayMs, or NO_STAMP.
    val worstGroupStamp: Long,
    val longestStuckStamp: Long,
    val longestBlockStamp: Long,
    val longestDispatchDelayStamp: Long,
) {

    override fun toString(): String = buildString {
        append("VitalsSnapshot(")
        counts.appendTo(this)
        append(", worstGroupStamp=").append(worstGroupStamp)
            .append(", longestStuckStamp=").append(longestStuckStamp)
            .append(", longestBlockStamp=").append(longestBlockStamp)
            .append(", longestDispatchDelayStamp=").append(longestDispatchDelayStamp)
        append(')')
    }

    companion object {
        /**
         * The stamp of a snapshot that holds none. Stamps are 32-bit generations, so it never matches a slot.
         */
        const val NO_STAMP: Long = -1L
    }
}
