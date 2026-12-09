package io.embrace.android.embracesdk.internal.vitals.screenload

/**
 * How a screen load ended.
 */
internal enum class ScreenLoadOutcome(val value: String) {
    /**
     * The destination settled: it went quiet for the idle threshold within the timeout.
     */
    Settled("settled"),

    /**
     * The destination never settled within the timeout (e.g. continuously animating content). The load
     * is reported ending at the first frame after navigation end — the earliest plausible "loaded" moment.
     */
    TimedOut("timed_out"),

    /**
     * The user tapped again after navigation end, while the destination was still settling — the screen
     * was interactive enough to act on, so the load is reported ending at that tap rather than waiting for
     * a settle the user pre-empted.
     */
    UserInterrupted("user_interrupted"),

    /**
     * A new (touchless) navigation started while the destination was still settling — the screen was shown
     * long enough to navigate away from, so it is treated as loaded and reported ending at its last
     * rendered activity (frame or focus gain), not the interrupting navigation moment. A fresh load opens
     * for the new destination. An interruption preceded by a fresh tap is a [UserInterrupted] instead.
     */
    NavigationInterrupted("navigation_interrupted"),
}
