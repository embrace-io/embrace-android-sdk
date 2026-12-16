package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.semconv.EmbVitalsAttributes

/**
 * Writes the vitals of a period, such as a screen or a focal moment, from its [totals] through [set]. Counts and milliseconds are
 * written as `Long` and normalized frames as `Double`, and values that are zero are left off.
 */
internal inline fun writePeriodVitals(totals: VitalsTotals, set: (key: String, value: Any) -> Unit) {
    setNonZero(EmbVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES, totals.counts.droppedFrames, set)
    setNonZero(EmbVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES, totals.counts.expectedFrames, set)
    if (totals.counts.jankNanos > 0L) {
        set(EmbVitalsAttributes.SMOOTHNESS_NORMALIZED_DROPPED_FRAMES, totals.normalizedDroppedFrames)
    }
    setNonZero(EmbVitalsAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES, totals.worstWindowDroppedFrames.toLong(), set)
    setNonZero(EmbVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS, totals.longestStuckMs.toLong(), set)
    setNonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS, totals.counts.totalBlockedMs, set)
    setNonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT, totals.counts.blockCount, set)
    setNonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS, totals.longestBlockMs.toLong(), set)
    setNonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS, totals.longestDispatchDelayMs.toLong(), set)
}

private inline fun setNonZero(key: String, value: Long, set: (key: String, value: Any) -> Unit) {
    if (value > 0L) {
        set(key, value)
    }
}
