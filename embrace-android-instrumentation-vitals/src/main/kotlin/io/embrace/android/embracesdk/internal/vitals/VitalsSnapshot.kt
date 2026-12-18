package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.vitals.util.Histogram

/**
 * The cumulative counts of [VitalsCollector] at one point in time, for the start of a period whose totals are read with
 * [VitalsCollector.totalsSince].
 *
 * A snapshot taken with [VitalsCollector.snapshot] also holds a stamp on each of the collector's maximums, taken with the totals,
 * so [VitalsCollector.totalsSince] can read the maximums since the start with the totals. Each stamp holds a slot until it is read,
 * so a start snapshot must end with exactly one [VitalsCollector.totalsSince] or [VitalsCollector.release], even if its values are
 * unused, as reading one twice can free another holder's slot. Those from [VitalsCollector.snapshotTotalsOnly] hold [NO_STAMP], which
 * reads as nothing and frees nothing.
 *
 * It isn't a data class: a stamp is a handle on a slot rather than a value, so copying a snapshot or comparing two would be
 * meaningless.
 */
internal class VitalsSnapshot(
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
    // Stamps on VitalsCollector.groupDroppedFramesMax, stuckRunMs, blockMs and dispatchDelayMs, or NO_STAMP.
    val worstGroupStamp: Long,
    val longestStuckStamp: Long,
    val longestBlockStamp: Long,
    val longestDispatchDelayStamp: Long,
) : AbstractVitalsCounts() {

    override fun appendFields(builder: StringBuilder) {
        super.appendFields(builder)
        builder.append(", worstGroupStamp=").append(worstGroupStamp)
            .append(", longestStuckStamp=").append(longestStuckStamp)
            .append(", longestBlockStamp=").append(longestBlockStamp)
            .append(", longestDispatchDelayStamp=").append(longestDispatchDelayStamp)
    }

    companion object {
        /**
         * The stamp of a snapshot that holds none. Stamps are 32-bit generations, so it never matches a slot.
         */
        const val NO_STAMP: Long = -1L
    }
}
