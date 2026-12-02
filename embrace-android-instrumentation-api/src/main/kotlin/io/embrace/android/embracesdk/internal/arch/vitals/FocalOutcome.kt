package io.embrace.android.embracesdk.internal.arch.vitals

/**
 * How a focal moment ended.
 */
enum class FocalOutcome {
    /**
     * The screen settled: no redraw and no touch for the idle threshold.
     */
    Settled,

    /**
     * The focal moment was cut short before settling: the screen changed.
     */
    Interrupted,

    /**
     * The focal moment ran for the timeout past its latest input without settling, such as during continuous redraw.
     */
    Timeout,
}
