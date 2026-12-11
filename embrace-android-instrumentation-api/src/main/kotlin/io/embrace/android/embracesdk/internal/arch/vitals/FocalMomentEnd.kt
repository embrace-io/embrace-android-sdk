package io.embrace.android.embracesdk.internal.arch.vitals

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A focal moment ended with [outcome], as the [type] decided while it was open. Its final window spans [startUptimeNanos] to
 * [endUptimeNanos] on the `SystemClock.uptimeMillis` timebase (in nanoseconds), starting at [startEpochMs] on the wall clock. The
 * window may start before its [FocalMomentStart.openedUptimeNanos], as a moment is back-dated to cover the render of a frame already
 * in flight when it opened, and the start of a janky frame group already in progress that it counts. [reported] is whether any
 * vital marked it as worth reporting while it was open.
 *
 * Emitted on the Vitals thread, and delivered synchronously to every handler there.
 */
data class FocalMomentEnd(
    val type: FocalMomentType,
    val outcome: FocalOutcome,
    val startUptimeNanos: Long,
    val startEpochMs: Long,
    val endUptimeNanos: Long,
    val reported: Boolean,
) {
    companion object {
        /**
         * The channel every focal moment end is emitted on.
         */
        val KEY: EventKey<FocalMomentEnd> = EventKey()
    }
}
