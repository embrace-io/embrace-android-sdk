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

    // Not a data class: a copy would drop the written attributes, and equality would ignore them. Written and read only on the
    // Vitals thread, and allocated on the first write, so a moment nothing writes on allocates nothing.
    private var momentAttributes: LinkedHashMap<String, Any>? = null

    /**
     * Sets an attribute summarizing the focal moment, replacing any value already written for [key]. Only call this while handling
     * the event. The value keeps its type when it is recorded.
     */
    fun setAttribute(key: String, value: Any) {
        val attributes = momentAttributes ?: LinkedHashMap<String, Any>().also { momentAttributes = it }
        attributes[key] = value
    }

    /**
     * The attributes written with [setAttribute], complete once every handler has run.
     */
    fun writtenAttributes(): Map<String, Any> = momentAttributes ?: emptyMap()

    companion object {
        /**
         * The channel every focal moment end is emitted on. Handlers are invoked synchronously on the Vitals thread.
         */
        val KEY: EventKey<FocalMomentEnd> = EventKey()
    }
}
