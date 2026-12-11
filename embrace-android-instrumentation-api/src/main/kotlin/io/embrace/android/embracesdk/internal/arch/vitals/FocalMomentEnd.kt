package io.embrace.android.embracesdk.internal.arch.vitals

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A focal moment has ended.
 */
class FocalMomentEnd(

    /**
     * The kind of focal moment.
     */
    val type: FocalMomentType,

    /**
     * How the focal moment ended.
     */
    val outcome: FocalOutcome,

    /**
     * When the focal moment's window starts, in nanoseconds on the `SystemClock.uptimeMillis` timebase. This can be earlier than
     * its [FocalMomentStart.openedUptimeNanos].
     */
    val startUptimeNanos: Long,

    /**
     * When the focal moment's window starts, in milliseconds on the wall clock.
     */
    val startEpochMs: Long,

    /**
     * When the focal moment's window ends, in nanoseconds on the `SystemClock.uptimeMillis` timebase.
     */
    val endUptimeNanos: Long,

    /**
     * Whether any vital marked the focal moment for report.
     */
    val reported: Boolean,
) {

    private var momentAttributes: MutableMap<String, Any>? = null

    /**
     * Sets an attribute on the focal moment, replacing any earlier value for [key]. This should only be called while handling the
     * event, and [value] is recorded as its own type rather than as a string.
     */
    fun setAttribute(key: String, value: Any) {
        val attributes = momentAttributes ?: LinkedHashMap<String, Any>().also { momentAttributes = it }
        attributes[key] = value
    }

    /**
     * The attributes set with [setAttribute] by the handlers that have run so far.
     */
    fun writtenAttributes(): Map<String, Any> = momentAttributes ?: emptyMap()

    companion object {
        /**
         * The channel every focal moment end is emitted on. Handlers are invoked synchronously on the Vitals thread.
         */
        val KEY: EventKey<FocalMomentEnd> = EventKey()
    }
}
