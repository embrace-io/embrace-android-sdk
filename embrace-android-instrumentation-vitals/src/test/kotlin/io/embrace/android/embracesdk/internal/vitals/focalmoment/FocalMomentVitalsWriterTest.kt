package io.embrace.android.embracesdk.internal.vitals.focalmoment

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.VitalsTotals
import io.embrace.android.embracesdk.semconv.EmbFocalMomentAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FocalMomentVitalsWriterTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val collector = VitalsCollector(eventBus).apply { subscribe() }

    @Test
    fun `a reported moment carries every vital between its start and its end, each with its type`() {
        subscribeWriter()
        // before the moment: none of it counts
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms)
        block(durationMs = 300L)
        collector.onDispatchDelay(250L)
        frame(jankNanos = 0L, expectedFrames = 1) // ends the stuck run from before the moment

        start()
        collector.onDispatchDelay(30L)
        // two seconds after the janky frame before the moment, so it's in a group of its own
        frame(jankNanos = 50.ms, expectedFrames = 4, stuckNanos = 50.ms, vsyncNanos = 2_000.ms)
        block(durationMs = 120L)
        val end = end(reported = true)

        // after the moment: none of it counts either
        frame(jankNanos = 200.ms, expectedFrames = 13, stuckNanos = 200.ms, vsyncNanos = 4_000.ms)

        assertEquals(
            mapOf(
                EmbFocalMomentAttributes.SMOOTHNESS_DROPPED_FRAMES to 3L,
                EmbFocalMomentAttributes.SMOOTHNESS_EXPECTED_FRAMES to 4L,
                EmbFocalMomentAttributes.SMOOTHNESS_NORMALIZED_DROPPED_FRAMES to referenceFrames(50.ms),
                EmbFocalMomentAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES to 3L,
                EmbFocalMomentAttributes.SMOOTHNESS_LONGEST_STUCK_MS to 50L,
                EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS to 120L,
                EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT to 1L,
                EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS to 120L,
                EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS to 30L,
            ),
            end.writtenAttributes(),
        )
    }

    @Test
    fun `an unreported moment writes nothing, and frees its stamps so a long-lived period's stay valid`() {
        subscribeWriter()
        val screen = collector.snapshot() // held across every moment below, as a screen's is

        // far more moments than a buffer has slots: any stamp a moment held on to would evict the screen's
        repeat(20) {
            start()
            frame(jankNanos = 50.ms, expectedFrames = 4, stuckNanos = 50.ms, vsyncNanos = (it * 2_000L).ms)
            frame(jankNanos = 0L, expectedFrames = 1) // ends the stuck run, so each moment's is its own
            block(durationMs = 120L)
            collector.onDispatchDelay(30L)
            assertTrue(end(reported = false).writtenAttributes().isEmpty())
        }

        val totals = collector.totalsSince(screen)
        assertEquals("not evicted", 3, totals.worstWindowDroppedFrames)
        assertEquals(50, totals.longestStuckMs)
        assertEquals(120, totals.longestBlockMs)
        assertEquals(30, totals.longestDispatchDelayMs)
    }

    @Test
    fun `the moment's own dispatch delay is on it, sampled at the default order on its start`() {
        // registered ahead of the writer, as a capture can be: the writer's lower order still stamps the buffer first
        eventBus.addHandler(FocalMomentStart.KEY, EventHandler<FocalMomentStart> { collector.onDispatchDelay(40L) })
        subscribeWriter()

        start()
        val end = end(reported = true)

        assertEquals(40L, end.writtenAttributes()[EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS])
    }

    @Test
    fun `a janky frame group already in progress at the start counts in full in the worst window`() {
        subscribeWriter()
        frame(jankNanos = 100.ms, expectedFrames = 7) // starts a group: 6 reference frames so far

        start()
        frame(jankNanos = 100.ms, expectedFrames = 7, vsyncNanos = 500.ms) // the same group, now 12 reference frames
        val end = end(reported = true)

        val written = end.writtenAttributes()
        assertEquals("the whole group", 12L, written[EmbFocalMomentAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES])
        assertEquals("but only the moment's own frames are totalled", 6L, written[EmbFocalMomentAttributes.SMOOTHNESS_DROPPED_FRAMES])
    }

    @Test
    fun `closing releases the open moment's snapshot, and its end then writes nothing`() {
        val writer = subscribeWriter()
        val screen = collector.snapshot()
        frame(jankNanos = 100.ms, expectedFrames = 7) // a sample, so the screen's stamps are the oldest

        start()
        writer.close()
        // ended after closing: the writer no longer handles it, and its stamps were already released
        assertTrue(end(reported = true).writtenAttributes().isEmpty())

        // with the screen's, these fill every slot: a stamp the writer still held would evict the screen's, the oldest
        val others = List(SLOTS - 1) { collector.snapshot() }
        assertEquals("not evicted", 6, collector.totalsSince(screen).worstWindowDroppedFrames)
        others.forEach(collector::release)
    }

    private fun subscribeWriter() = FocalMomentVitalsWriter(eventBus, collector).apply { subscribe() }

    private fun start() =
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))

    /** Ends the open moment, returning its end once every handler has written on it. */
    private fun end(reported: Boolean): FocalMomentEnd =
        FocalMomentEnd(FocalMomentType.Interaction, FocalOutcome.Settled, 0L, 0L, 100.ms, reported).also {
            eventBus.emit(FocalMomentEnd.KEY, it)
        }

    private fun frame(jankNanos: Long, expectedFrames: Int, stuckNanos: Long = 0L, vsyncNanos: Long = 0L) =
        collector.onFrame(vsyncNanos = vsyncNanos, frameDispatchNanos = vsyncNanos, jankNanos, stuckNanos, expectedFrames)

    private fun block(durationMs: Long) = eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))

    /** [jankNanos] in 60fps reference frames, as the collector computes it. */
    private fun referenceFrames(jankNanos: Long): Double = jankNanos / VitalsTotals.REFERENCE_FRAME_NANOS

    private val Int.ms: Long get() = this * 1_000_000L
    private val Long.ms: Long get() = this * 1_000_000L

    private companion object {
        // the slots each of the collector's maximum buffers has
        const val SLOTS = 7
    }
}
