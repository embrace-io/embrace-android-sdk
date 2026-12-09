package io.embrace.android.embracesdk.internal.arch.vitals

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A focal moment has opened. Focal moments never overlap, so each start is followed by its [FocalMomentEnd] before the next start.
 */
data class FocalMomentStart(

    /**
     * When the focal moment opened, in nanoseconds on the `SystemClock.uptimeMillis` timebase.
     */
    val openedUptimeNanos: Long,

    /**
     * When the focal moment opened, in milliseconds on the wall clock.
     */
    val openedEpochMs: Long,

    /**
     * When the touch-down that opened the focal moment occurred, in milliseconds on the `SystemClock.uptimeMillis` timebase, or
     * [NO_INPUT] if no touch-down opened it.
     */
    val inputEventUptimeMs: Long,

    /**
     * When the main thread processed the touch-down that opened the focal moment, in milliseconds on the `SystemClock.uptimeMillis`
     * timebase, or [NO_INPUT] if no touch-down opened it.
     */
    val inputProcessedUptimeMs: Long,
) {

    /**
     * Whether a touch-down opened the focal moment.
     */
    val hasInput: Boolean
        get() = inputEventUptimeMs != NO_INPUT

    companion object {
        /**
         * The input times of a focal moment that no touch-down opened.
         */
        const val NO_INPUT: Long = -1L

        /**
         * The channel every focal moment start is emitted on. Handlers are invoked synchronously on the Vitals thread.
         */
        val KEY: EventKey<FocalMomentStart> = EventKey()
    }
}
