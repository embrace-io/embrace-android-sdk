package io.embrace.android.embracesdk.internal.arch.vitals

/**
 * How a focal moment ended.
 */
enum class FocalOutcome {
    /**
     * The screen settled: no redraw and no touch for the idle threshold.
     */
    SETTLED,

    /**
     * The focal moment was cut short before settling: the screen changed.
     */
    INTERRUPTED,
}
