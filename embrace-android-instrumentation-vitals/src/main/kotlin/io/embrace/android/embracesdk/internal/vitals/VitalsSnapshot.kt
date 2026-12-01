package io.embrace.android.embracesdk.internal.vitals

/**
 * The cumulative counts of [VitalsCollector] at one point in time, for the start of a period whose totals are read with
 * [VitalsCollector.totalsSince].
 */
internal class VitalsSnapshot(
    override val frameCount: Long,
    override val expectedFrames: Long,
    override val droppedFrames: Long,
    override val jankNanos: Long,
    override val totalBlockedMs: Long,
    override val blockCount: Long,
) : AbstractVitalsCounts()
