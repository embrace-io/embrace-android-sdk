package io.embrace.android.embracesdk.internal.vitals.focalmoment

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd

/**
 * Tracks focal moments, the windows of time while the user is actively engaged, emitting each one's start and end.
 */
internal interface FocalMomentTracker {

    /**
     * How long a focal moment must be quiet (no redraw, no touch) before it settles.
     */
    val idleThresholdMs: Long

    /**
     * How long a focal moment must be quiet before it settles while a touch is held down (press and hold).
     */
    val heldIdleThresholdMs: Long

    /**
     * Marks the open focal moment as worth reporting, so it ends with [FocalMomentEnd.reported] set. Any vital may mark it, and
     * marking it again is a no-op. With no moment open it does nothing, so it never marks the next one. This should be called
     * as soon as a vital crosses its reporting threshold.
     *
     * A mark must be made no later than the moment's last frame or block: once its [FocalMomentEnd] is being delivered the moment
     * has ended, and a mark made then is ignored.
     */
    @WorkerThread
    fun markForReport()

    /**
     * Back-dates the open focal moment's window to [startNanos], on the `SystemClock.uptimeMillis` timebase in nanoseconds, if that
     * predates its start, so the moment covers everything a capture counts in it, such as a janky frame group already in progress
     * when it opened. With no moment open it does nothing.
     */
    @WorkerThread
    fun backdateTo(startNanos: Long)

    companion object {
        const val DEFAULT_IDLE_THRESHOLD_MS = 100L

        /**
         * The idle threshold while a touch is held down (press and hold): if no move arrives within this time, which it really
         * should, the focal moment settles.
         */
        const val DEFAULT_HELD_IDLE_THRESHOLD_MS = 500L

        /**
         * How long a focal moment may run past its latest input before it ends as timed out.
         */
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}
