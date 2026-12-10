package io.embrace.android.embracesdk.internal.config.resolved

/**
 * Resolved vitals (smoothness / screen-load / interaction responsiveness) config.
 */
interface VitalsConfig {

    /**
     * How long a smoothness focal moment must be idle (no redraw, no touch) before it is considered settled.
     */
    val smoothnessIdleThresholdMs: Long

    /**
     * The "press and hold" settle threshold used when no move event arrives within the idle threshold.
     */
    val smoothnessHeldIdleThresholdMs: Long

    /**
     * The grace multiplier applied to a frame's budget/deadline before it is considered janky.
     */
    val jankHeuristicMultiplier: Double

    /**
     * How long a screen-load destination must be idle before it is considered settled.
     */
    val screenLoadIdleThresholdMs: Long

    /**
     * Maximum time a screen-load is allowed to run before being force-reported as timed out.
     */
    val screenLoadTimeoutMs: Long

    /**
     * Maximum time between a tap and the navigation start event for the two to be linked as one screen load.
     */
    val screenLoadNavTimeoutMs: Long

    /**
     * The maximum number of vitals spans (focal moment, smoothness, screen-load and interaction responsiveness combined) that may be
     * emitted per session part. Vitals emits spans per reported focal moment and per navigation, so this caps the share of the
     * session's span budget that the feature can consume.
     */
    val spanLimit: Int

    /**
     * The minimum main-thread probe lateness that the interaction-responsiveness vital counts as a block.
     */
    val interactionResponsivenessBlockThresholdMs: Long

    /**
     * A focal moment is reported once one group of its janky frames drops at least this many 60fps reference frames in the second
     * from the group's first.
     */
    val smoothnessReportDroppedFramesPerSecond: Int

    /**
     * A focal moment is reported once a main-thread block, or the dispatch delay of the touch-down that opened it, lasts at least
     * this long.
     */
    val interactionResponsivenessReportMs: Long

    /**
     * How long a focal moment may run past its latest input before it ends as timed out.
     */
    val smoothnessTimeoutMs: Long

    companion object {
        const val DEFAULT_SMOOTHNESS_IDLE_THRESHOLD_MS: Long = 100L
        const val DEFAULT_SMOOTHNESS_HELD_IDLE_THRESHOLD_MS: Long = 500L
        const val DEFAULT_JANK_HEURISTIC_MULTIPLIER: Double = 2.0
        const val DEFAULT_SCREEN_LOAD_IDLE_THRESHOLD_MS: Long = 1000L
        const val DEFAULT_SCREEN_LOAD_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_SCREEN_LOAD_NAV_TIMEOUT_MS: Long = 500L
        const val DEFAULT_SPAN_LIMIT: Int = 250
        const val DEFAULT_INTERACTION_RESPONSIVENESS_BLOCK_THRESHOLD_MS: Long = 50L
        const val DEFAULT_SMOOTHNESS_REPORT_DROPPED_FRAMES_PER_SECOND: Int = 10
        const val DEFAULT_INTERACTION_RESPONSIVENESS_REPORT_MS: Long = 200L
        const val DEFAULT_SMOOTHNESS_TIMEOUT_MS: Long = 5_000L
    }
}

/**
 * Creates a [VitalsConfig]. A provider returning null means the default is used.
 */
inline fun VitalsConfig(
    crossinline smoothnessIdleThresholdMs: () -> Long? = { null },
    crossinline smoothnessHeldIdleThresholdMs: () -> Long? = { null },
    crossinline jankHeuristicMultiplier: () -> Double? = { null },
    crossinline screenLoadIdleThresholdMs: () -> Long? = { null },
    crossinline screenLoadTimeoutMs: () -> Long? = { null },
    crossinline screenLoadNavTimeoutMs: () -> Long? = { null },
    crossinline spanLimit: () -> Int? = { null },
    crossinline interactionResponsivenessBlockThresholdMs: () -> Long? = { null },
    crossinline smoothnessReportDroppedFramesPerSecond: () -> Int? = { null },
    crossinline interactionResponsivenessReportMs: () -> Long? = { null },
    crossinline smoothnessTimeoutMs: () -> Long? = { null },
): VitalsConfig = object : VitalsConfig {
    override val smoothnessIdleThresholdMs: Long =
        smoothnessIdleThresholdMs() ?: VitalsConfig.DEFAULT_SMOOTHNESS_IDLE_THRESHOLD_MS
    override val smoothnessHeldIdleThresholdMs: Long =
        smoothnessHeldIdleThresholdMs() ?: VitalsConfig.DEFAULT_SMOOTHNESS_HELD_IDLE_THRESHOLD_MS
    override val jankHeuristicMultiplier: Double =
        jankHeuristicMultiplier() ?: VitalsConfig.DEFAULT_JANK_HEURISTIC_MULTIPLIER
    override val screenLoadIdleThresholdMs: Long =
        screenLoadIdleThresholdMs() ?: VitalsConfig.DEFAULT_SCREEN_LOAD_IDLE_THRESHOLD_MS
    override val screenLoadTimeoutMs: Long = screenLoadTimeoutMs() ?: VitalsConfig.DEFAULT_SCREEN_LOAD_TIMEOUT_MS
    override val screenLoadNavTimeoutMs: Long =
        screenLoadNavTimeoutMs() ?: VitalsConfig.DEFAULT_SCREEN_LOAD_NAV_TIMEOUT_MS
    override val spanLimit: Int = spanLimit() ?: VitalsConfig.DEFAULT_SPAN_LIMIT
    override val interactionResponsivenessBlockThresholdMs: Long =
        interactionResponsivenessBlockThresholdMs() ?: VitalsConfig.DEFAULT_INTERACTION_RESPONSIVENESS_BLOCK_THRESHOLD_MS
    override val smoothnessReportDroppedFramesPerSecond: Int =
        smoothnessReportDroppedFramesPerSecond() ?: VitalsConfig.DEFAULT_SMOOTHNESS_REPORT_DROPPED_FRAMES_PER_SECOND
    override val interactionResponsivenessReportMs: Long =
        interactionResponsivenessReportMs() ?: VitalsConfig.DEFAULT_INTERACTION_RESPONSIVENESS_REPORT_MS
    override val smoothnessTimeoutMs: Long = smoothnessTimeoutMs() ?: VitalsConfig.DEFAULT_SMOOTHNESS_TIMEOUT_MS
}
