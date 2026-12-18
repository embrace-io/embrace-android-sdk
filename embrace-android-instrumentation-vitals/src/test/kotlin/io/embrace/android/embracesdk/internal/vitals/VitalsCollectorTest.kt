package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import io.embrace.android.embracesdk.internal.vitals.util.Histogram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class VitalsCollectorTest {

    // Fresh for each test, as JUnit creates an instance per test; vals, as a value class property can't be lateinit.
    private val eventBus = EventBus(FakeErrorHandler())
    private val collector = VitalsCollector(eventBus).apply { subscribe() }

    // The collector's duration histogram before any moment, to build expected histograms over the same buckets.
    private val noDurations: Histogram = collector.snapshotTotalsOnly().focalMomentDurations

    @Test
    fun `frames and blocks accumulate, and a dropped frame counts every vsync but the one it appeared on as dropped`() {
        frame(jankNanos = 0L, expectedFrames = 1)
        frame(jankNanos = 40.ms, expectedFrames = 3)
        block(durationMs = 120L)
        block(durationMs = 80L)

        assertSnapshot(
            snapshot(
                frameCount = 2L,
                expectedFrames = 4L,
                droppedFrames = 2L,
                jankNanos = 40.ms,
                totalBlockedMs = 200L,
                blockCount = 2L,
            ),
            collector.snapshotTotalsOnly(),
        )
        assertEquals("the same counts, packed", FrameCounts(dropped = 2L, expected = 4L), collector.frameCounts())
    }

    @Test
    fun `the totals since a snapshot are only what happened after it`() {
        frame(jankNanos = 100.ms, expectedFrames = 7)
        block(durationMs = 300L)
        moment(FocalOutcome.Settled, durationMs = 6_000L, reported = true)
        val start = collector.snapshotTotalsOnly()

        frame(jankNanos = 0L, expectedFrames = 1)
        frame(jankNanos = 20.ms, expectedFrames = 2)
        block(durationMs = 60L)
        moment(FocalOutcome.Interrupted, durationMs = 100L, reported = false)

        assertTotals(
            totals(
                frameCount = 2L,
                expectedFrames = 3L,
                droppedFrames = 1L,
                jankNanos = 20.ms,
                totalBlockedMs = 60L,
                blockCount = 1L,
                interruptedMoments = 1L,
                successfulMoments = 1L,
                focalDurationMs = 100L,
                focalMomentDurations = durations(100L),
            ),
            collector.totalsSince(start),
        )
    }

    @Test
    fun `moments are counted by outcome, and those no vital marked as successful`() {
        moment(FocalOutcome.Settled, durationMs = 100L, reported = false)
        moment(FocalOutcome.Interrupted, durationMs = 100L, reported = true)
        moment(FocalOutcome.Timeout, durationMs = 100L, reported = false)

        val totals = collector.snapshotTotalsOnly()
        assertEquals(1L, totals.settledMoments)
        assertEquals(1L, totals.interruptedMoments)
        assertEquals(1L, totals.timeoutMoments)
        assertEquals(2L, totals.successfulMoments)
        assertEquals(300L, totals.focalDurationMs)
    }

    @Test
    fun `moment durations land in the first bucket whose edge they don't exceed`() {
        assertTrue("no moments", collector.snapshotTotalsOnly().focalMomentDurations.isEmpty)

        listOf(250L, 251L, 5_000L, 5_001L).forEach { durationMs ->
            moment(FocalOutcome.Settled, durationMs = durationMs, reported = false)
        }

        assertEquals("1,1,0,0,1,1", collector.snapshotTotalsOnly().focalMomentDurations.toString())
    }

    @Test
    fun `only jank while a moment is open is focal`() {
        val start = collector.snapshotTotalsOnly()
        frame(jankNanos = 100.ms, expectedFrames = 7)
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))
        frame(jankNanos = 20.ms, expectedFrames = 2)
        endMoment(FocalOutcome.Settled, durationMs = 100L, reported = false)
        frame(jankNanos = 50.ms, expectedFrames = 4)

        val totals = collector.totalsSince(start)
        assertEquals(170.ms, totals.jankNanos)
        assertEquals(20.ms, totals.focalJankNanos)
        assertEquals(20.ms / VitalsTotals.REFERENCE_FRAME_NANOS, totals.focalNormalizedDroppedFrames, 0.001)
    }

    @Test
    fun `normalized dropped frames are jank in 60fps reference frames`() {
        val start = collector.snapshotTotalsOnly()
        // one 120Hz frame of jank is half a reference frame, and one second of it is 60
        frame(jankNanos = 1_000_000_000L / 120, expectedFrames = 2)
        assertEquals(0.5, collector.totalsSince(start).normalizedDroppedFrames, 0.001)

        frame(jankNanos = 1_000_000_000L, expectedFrames = 120)
        assertEquals(60.5, collector.totalsSince(start).normalizedDroppedFrames, 0.001)
    }

    @Test
    fun `blocks are not counted after close`() {
        block(durationMs = 100L)
        collector.close()
        block(durationMs = 100L)

        assertEquals(100L, collector.snapshotTotalsOnly().totalBlockedMs)
        assertEquals(1L, collector.snapshotTotalsOnly().blockCount)
    }

    @Test
    fun `a snapshot stamps every maximum with its totals, totalsSince reads them, and a totals-only snapshot holds none`() {
        block(durationMs = 300L)
        collector.onDispatchDelay(250L)
        val start = collector.snapshot()
        stuck(50) // 25ms of jank: 2 reference frames, rounded
        block(durationMs = 120L)
        collector.onDispatchDelay(30L)
        collector.onDispatchDelay(80L)
        val unstamped = collector.snapshotTotalsOnly()

        // the block and dispatch delay before the start aren't counted
        val totals = collector.totalsSince(start)
        assertEquals(2, totals.worstWindowDroppedFrames)
        assertEquals(50, totals.longestStuckMs)
        assertEquals(120, totals.longestBlockMs)
        assertEquals(80, totals.longestDispatchDelayMs)

        assertEquals(VitalsSnapshot.NO_STAMP, unstamped.worstGroupStamp)
        assertEquals(VitalsSnapshot.NO_STAMP, unstamped.longestStuckStamp)
        assertEquals(VitalsSnapshot.NO_STAMP, unstamped.longestBlockStamp)
        assertEquals(VitalsSnapshot.NO_STAMP, unstamped.longestDispatchDelayStamp)
        val unstampedTotals = collector.totalsSince(unstamped)
        assertEquals("reads as nothing", 0, unstampedTotals.longestBlockMs)
        assertEquals(0, unstampedTotals.longestDispatchDelayMs)
    }

    @Test
    fun `release frees a snapshot's stamps, so a later period's stamps still read`() {
        val held = collector.snapshot()
        repeat(MANY_PERIODS) {
            collector.release(collector.snapshot())
        }
        block(durationMs = 120L)
        collector.onDispatchDelay(40L)

        val totals = collector.totalsSince(held)
        assertEquals("the held snapshot's stamps weren't evicted", 120, totals.longestBlockMs)
        assertEquals(40, totals.longestDispatchDelayMs)
    }

    @Test
    fun `a block stamp reads the longest block after it, and 0 when there were none`() {
        block(durationMs = 300L)
        val stamp = collector.blockMs.stamp()
        block(durationMs = 120L)
        block(durationMs = 80L)

        assertEquals(120, collector.blockMs.takeMax(stamp))
        assertEquals(0, collector.blockMs.takeMax(collector.blockMs.stamp()))
    }

    @Test
    fun `consecutive janky frames are one stuck run, and an on-time frame ends it`() {
        val backToBack = collector.stuckRunMs.stamp()
        repeat(3) { stuck(100) }
        assertEquals(300, collector.stuckRunMs.takeMax(backToBack))
        onTime()

        val broken = collector.stuckRunMs.stamp()
        stuck(100)
        stuck(100)
        onTime()
        stuck(100)
        assertEquals(200, collector.stuckRunMs.takeMax(broken))
    }

    @Test
    fun `a stuck run stamp sees only the runs after it, however long it is held`() {
        val before = collector.stuckRunMs.stamp()
        repeat(3) { stuck(100) }
        onTime()
        val after = collector.stuckRunMs.stamp()

        // ten minutes at 60fps of shorter runs
        repeat(TEN_MINUTES_OF_FRAMES / 2) {
            stuck(50)
            onTime()
        }

        assertEquals(50, collector.stuckRunMs.takeMax(after))
        assertEquals(300, collector.stuckRunMs.takeMax(before))
    }

    @Test
    fun `ten 48ms frames in one second at 60Hz give their summed jank in whole reference frames`() {
        val stamp = collector.groupDroppedFramesMax.stamp()
        // each overruns the 2x budget of 33.3ms by 14.7ms: 146.7ms in all, 8.8 reference frames
        repeat(10) { i ->
            janky(vsyncMs = i * 100, jankNanos = 48.ms - 2 * SIXTY_HZ)
            onTime()
        }

        assertEquals(9, collector.groupDroppedFrames)
        assertEquals(9, collector.groupDroppedFramesMax.takeMax(stamp))
    }

    @Test
    fun `a janky frame a second after its group's first one starts a group at its dispatch, and a stamp sees only later groups`() {
        val before = collector.groupDroppedFramesMax.stamp()
        janky(vsyncMs = 1_000, jankNanos = 50.ms)
        val between = collector.groupDroppedFramesMax.stamp()
        janky(vsyncMs = 2_000, jankNanos = 25.ms)

        assertEquals(dispatchNanos(vsyncMs = 2_000, jankNanos = 25.ms), collector.groupStartNanos)
        assertEquals(2, collector.groupDroppedFrames)
        assertEquals(2, collector.groupDroppedFramesMax.takeMax(between))
        assertEquals(3, collector.groupDroppedFramesMax.takeMax(before))
    }

    @Test
    fun `a two second stall gives a second's worth, 60 frames not 118`() {
        janky(vsyncMs = 5_000, jankNanos = 2_000.ms - 2 * SIXTY_HZ)

        assertEquals(60, collector.groupDroppedFrames)
    }

    @Test
    fun `a group in progress at a stamp counts in full, and still starts at its first janky frame's dispatch`() {
        janky(vsyncMs = 0, jankNanos = 100.ms)
        val stamp = collector.groupDroppedFramesMax.stamp()
        janky(vsyncMs = 500, jankNanos = 100.ms)

        assertEquals(12, collector.groupDroppedFramesMax.takeMax(stamp))
        assertEquals(dispatchNanos(vsyncMs = 0, jankNanos = 100.ms), collector.groupStartNanos)
    }

    private fun frame(jankNanos: Long, expectedFrames: Int) {
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = jankNanos, stuckNanos = 0L, expectedFrames = expectedFrames)
    }

    /** A janky frame that was stuck for [ms] of wall time no earlier frame covered. */
    private fun stuck(ms: Int) {
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = ms.ms / 2, stuckNanos = ms.ms, expectedFrames = 1)
    }

    private fun onTime() = frame(jankNanos = 0L, expectedFrames = 1)

    /** A frame that became visible at [vsyncMs] having overrun its 2x budget at 60Hz by [jankNanos]. */
    private fun janky(vsyncMs: Int, jankNanos: Long) {
        collector.onFrame(
            vsyncNanos = vsyncMs.ms,
            frameDispatchNanos = dispatchNanos(vsyncMs, jankNanos),
            jankNanos = jankNanos,
            stuckNanos = 0L,
            expectedFrames = 2,
        )
    }

    private fun dispatchNanos(vsyncMs: Int, jankNanos: Long) = vsyncMs.ms - jankNanos - 2 * SIXTY_HZ

    private fun block(durationMs: Long) = eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))

    /** A focal moment that starts, then ends after [durationMs] with [outcome]. */
    private fun moment(outcome: FocalOutcome, durationMs: Long, reported: Boolean) {
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))
        endMoment(outcome, durationMs, reported)
    }

    private fun endMoment(outcome: FocalOutcome, durationMs: Long, reported: Boolean) = eventBus.emit(
        FocalMomentEnd.KEY,
        FocalMomentEnd(FocalMomentType.Interaction, outcome, 0L, 0L, durationMs * 1_000_000L, reported),
    )

    /** A snapshot with every total not given at 0. */
    @Suppress("LongParameterList")
    private fun snapshot(
        frameCount: Long = 0L,
        expectedFrames: Long = 0L,
        droppedFrames: Long = 0L,
        jankNanos: Long = 0L,
        totalBlockedMs: Long = 0L,
        blockCount: Long = 0L,
        interruptedMoments: Long = 0L,
        successfulMoments: Long = 0L,
        focalDurationMs: Long = 0L,
        focalMomentDurations: Histogram = noDurations,
    ) = VitalsSnapshot(
        frameCount = frameCount,
        expectedFrames = expectedFrames,
        droppedFrames = droppedFrames,
        jankNanos = jankNanos,
        totalBlockedMs = totalBlockedMs,
        blockCount = blockCount,
        settledMoments = 0L,
        interruptedMoments = interruptedMoments,
        timeoutMoments = 0L,
        successfulMoments = successfulMoments,
        focalDurationMs = focalDurationMs,
        focalJankNanos = 0L,
        focalMomentDurations = focalMomentDurations,
        worstGroupStamp = VitalsSnapshot.NO_STAMP,
        longestStuckStamp = VitalsSnapshot.NO_STAMP,
        longestBlockStamp = VitalsSnapshot.NO_STAMP,
        longestDispatchDelayStamp = VitalsSnapshot.NO_STAMP,
    )

    /** The totals for a period with every total not given at 0. */
    @Suppress("LongParameterList")
    private fun totals(
        frameCount: Long = 0L,
        expectedFrames: Long = 0L,
        droppedFrames: Long = 0L,
        jankNanos: Long = 0L,
        totalBlockedMs: Long = 0L,
        blockCount: Long = 0L,
        interruptedMoments: Long = 0L,
        successfulMoments: Long = 0L,
        focalDurationMs: Long = 0L,
        focalMomentDurations: Histogram = noDurations,
    ) = VitalsTotals(
        frameCount = frameCount,
        expectedFrames = expectedFrames,
        droppedFrames = droppedFrames,
        jankNanos = jankNanos,
        totalBlockedMs = totalBlockedMs,
        blockCount = blockCount,
        settledMoments = 0L,
        interruptedMoments = interruptedMoments,
        timeoutMoments = 0L,
        successfulMoments = successfulMoments,
        focalDurationMs = focalDurationMs,
        focalJankNanos = 0L,
        focalMomentDurations = focalMomentDurations,
        worstWindowDroppedFrames = 0,
        longestStuckMs = 0,
        longestBlockMs = 0,
        longestDispatchDelayMs = 0,
    )

    private fun durations(vararg durationsMs: Long) = noDurations.copy().apply { durationsMs.forEach(::record) }

    /** Compares every field, by its `toString`, as a snapshot has no equality of its own. */
    private fun assertSnapshot(
        expected: VitalsSnapshot,
        actual: VitalsSnapshot,
    ) = assertEquals(expected.toString(), actual.toString())

    /** Compares every field, by its `toString`, as totals have no equality of their own. */
    private fun assertTotals(
        expected: VitalsTotals,
        actual: VitalsTotals,
    ) = assertEquals(expected.toString(), actual.toString())

    private val Int.ms: Long get() = this * 1_000_000L

    private companion object {
        const val TEN_MINUTES_OF_FRAMES = 10 * 60 * 60

        // well past a MaxBuffer's slots, so an unfreed stamp would evict the held one
        const val MANY_PERIODS = 20
        const val SIXTY_HZ = 16_666_667L
    }
}
