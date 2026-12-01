package io.embrace.android.embracesdk.internal.vitals

/**
 * The vitals [VitalsCollector] counts: cumulative at one point in time in a [VitalsSnapshot], or over a period in [VitalsTotals].
 */
internal abstract class AbstractVitalsCounts {

    /** Every frame rendered. */
    abstract val frameCount: Long

    /** The vsyncs those frames occupied: 1 per on-time frame, more for one that was dropped. */
    abstract val expectedFrames: Long

    /** The vsyncs a janky frame occupied besides the one it appeared on. */
    abstract val droppedFrames: Long

    /** How far janky frames overran their budget, in total. */
    abstract val jankNanos: Long

    /** The main thread's blocked time, as reported by MainThreadBlock events. */
    abstract val totalBlockedMs: Long

    /** The main-thread blocks reported by MainThreadBlock events. */
    abstract val blockCount: Long

    override fun toString(): String = buildString {
        append(javaClass.simpleName).append('(')
        appendFields(this)
        append(')')
    }

    /**
     * Appends every field as `name=value`, comma-separated, for [toString].
     */
    protected open fun appendFields(builder: StringBuilder) {
        builder.append("frameCount=").append(frameCount)
            .append(", expectedFrames=").append(expectedFrames)
            .append(", droppedFrames=").append(droppedFrames)
            .append(", jankNanos=").append(jankNanos)
            .append(", totalBlockedMs=").append(totalBlockedMs)
            .append(", blockCount=").append(blockCount)
    }
}
