package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Red-team cases for C11, the collector's own inputs and threads. Belongs beside `VitalsCollectorTest`.
 */
internal class RedTeamVitalsCollectorTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val collector = VitalsCollector(eventBus).apply { subscribe() }

    /**
     * V1 and V2: a frame with no expected-frame count, or a negative one, is one expected frame; a janky frame that took one vsync
     * drops none.
     */
    @Test
    fun `a frame with zero or negative expected frames counts as one, and a one-vsync janky frame drops none`() {
        val before = collector.snapshotTotalsOnly()
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 0)
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = 0L, stuckNanos = 0L, expectedFrames = -3)
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = 1L, stuckNanos = 1L, expectedFrames = 1)

        val totals = collector.totalsSince(before)
        assertEquals(3L, totals.frameCount)
        assertEquals(3L, totals.expectedFrames)
        assertEquals(0L, totals.droppedFrames)
    }

    /**
     * V7: a moment whose start the collector never saw (it subscribed mid-moment) is still counted when it ends.
     */
    @Test
    fun `a moment that ends with no start seen is counted by its outcome`() {
        val before = collector.snapshotTotalsOnly()
        eventBus.emit(FocalMomentEnd.KEY, FocalMomentEnd(FocalMomentType.Interaction, FocalOutcome.Timeout, 0L, 0L, 5_000_000_000L, true))

        val totals = collector.totalsSince(before)
        assertEquals(1L, totals.timeoutMoments)
        assertEquals(0L, totals.successfulMoments)
        assertEquals(5_000L, totals.focalDurationMs)
    }

    /**
     * V6: a moment whose end precedes its start (which a timeout below zero produces, see `RedTeamFocalMomentThresholdTest`) does
     * not take time off the total focal duration.
     */
    @Test
    fun `a moment that ends before it started adds no negative duration`() {
        val before = collector.snapshotTotalsOnly()
        eventBus.emit(
            FocalMomentEnd.KEY,
            FocalMomentEnd(FocalMomentType.Interaction, FocalOutcome.Timeout, 1_000_000_000L, 0L, 0L, false),
        )

        assertTrue(collector.totalsSince(before).focalDurationMs >= 0L)
    }

    /**
     * V5: a block reported with a duration beyond `Int.MAX_VALUE` ms is clamped for the longest block and counted in full in the total.
     */
    @Test
    fun `a block longer than an Int of milliseconds is clamped as the longest block`() {
        val before = collector.snapshot()
        eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(Int.MAX_VALUE.toLong() + 10L))

        assertEquals(Int.MAX_VALUE, collector.blockMs.takeMax(before.longestBlockStamp))
        collector.stuckRunMs.takeMax(before.longestStuckStamp)
        collector.groupDroppedFramesMax.takeMax(before.worstGroupStamp)
        assertEquals(Int.MAX_VALUE.toLong() + 10L, collector.totalsSince(before).totalBlockedMs)
    }

    /**
     * V20: snapshots and totals read on one thread while frames are counted on another never see a frame half-counted: every frame
     * here is janky and spans seven vsyncs, so the dropped and expected counts are always six and seven per frame.
     */
    @Test
    fun `totals read while frames are counted on another thread are never half-counted`() {
        val stop = AtomicBoolean(false)
        val torn = AtomicLong()
        val reads = AtomicLong()
        val frames = thread(name = "vitals-like") {
            while (!stop.get()) {
                collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = 1L, stuckNanos = 1L, expectedFrames = 7)
            }
        }
        val start = collector.snapshotTotalsOnly()
        val deadline = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < deadline) {
            val snapshot = collector.snapshot()
            val totals = collector.totalsSince(start)
            if (totals.expectedFrames != totals.frameCount * 7L || totals.droppedFrames != totals.frameCount * 6L) {
                torn.incrementAndGet()
            }
            collector.groupDroppedFramesMax.takeMax(snapshot.worstGroupStamp)
            collector.stuckRunMs.takeMax(snapshot.longestStuckStamp)
            collector.blockMs.takeMax(snapshot.longestBlockStamp)
            reads.incrementAndGet()
        }
        stop.set(true)
        frames.join()

        assertEquals("half-counted reads, of ${reads.get()}", 0L, torn.get())
    }
}
