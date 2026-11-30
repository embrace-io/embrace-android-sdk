package io.embrace.android.embracesdk.internal.arch.vitals

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A focal moment opened, at [openedUptimeNanos] on the `SystemClock.uptimeMillis` timebase (in nanoseconds) and [openedEpochMs] on
 * the wall clock. Focal moments never overlap: every start is followed by its [FocalMomentEnd] before the next start. It carries no
 * [FocalMomentType], as what kind of moment it is can be decided while it's open; its end carries the type it ended as.
 *
 * When a touch-down opened it, [inputEventUptimeMs] is when that touch-down occurred and [inputProcessedUptimeMs] is when the main
 * thread processed it, both in milliseconds on the `SystemClock.uptimeMillis` timebase. Both are [NO_INPUT] when it opened any
 * other way, such as on a touch move, which carries no timing.
 *
 * Emitted on the Vitals thread, and delivered synchronously to every handler there.
 */
data class FocalMomentStart(
    val openedUptimeNanos: Long,
    val openedEpochMs: Long,
    val inputEventUptimeMs: Long,
    val inputProcessedUptimeMs: Long,
) {

    /**
     * Whether a touch-down opened the focal moment, so [inputEventUptimeMs] and [inputProcessedUptimeMs] are set.
     */
    val hasInput: Boolean
        get() = inputEventUptimeMs != NO_INPUT

    companion object {
        /**
         * The input times of a focal moment that no touch-down opened.
         */
        const val NO_INPUT: Long = -1L

        /**
         * The channel every focal moment start is emitted on.
         */
        val KEY: EventKey<FocalMomentStart> = EventKey()
    }
}
