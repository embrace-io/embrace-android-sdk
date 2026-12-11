package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.semconv.EmbVitalsAttributes

/**
 * Writes the vitals of a period, such as a screen or a focal moment, through [set]: its [totals] from
 * [VitalsCollector.totalsSince], counts and maximums alike. Each attribute means the same wherever it's written, and keeps its type:
 * counts and milliseconds as `Long`, and normalized frames as `Double`. Values that are zero are left off.
 */
internal fun writePeriodVitals(totals: VitalsTotals, set: (key: String, value: Any) -> Unit) {
    set.nonZero(EmbVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES, totals.droppedFrames)
    set.nonZero(EmbVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES, totals.expectedFrames)
    if (totals.jankNanos > 0L) {
        set(EmbVitalsAttributes.SMOOTHNESS_NORMALIZED_DROPPED_FRAMES, totals.normalizedDroppedFrames)
    }
    set.nonZero(EmbVitalsAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES, totals.worstWindowDroppedFrames.toLong())
    set.nonZero(EmbVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS, totals.longestStuckMs.toLong())
    set.nonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS, totals.totalBlockedMs)
    set.nonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT, totals.blockCount)
    set.nonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS, totals.longestBlockMs.toLong())
    set.nonZero(EmbVitalsAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS, totals.longestDispatchDelayMs.toLong())
}

private fun ((String, Any) -> Unit).nonZero(key: String, value: Long) {
    if (value > 0L) {
        this(key, value)
    }
}
