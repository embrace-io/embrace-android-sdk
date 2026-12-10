package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ScreenVitalsWriterTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val collector = VitalsCollector(eventBus).apply { subscribe() }
    private val writer = ScreenVitalsWriter(eventBus, collector).apply { subscribe() }

    // The tags screens are lined up by; every screen shares an id, as a navigation screen shares its Activity's.
    private val activityScreen = Any()
    private val navigationScreen = Any()

    @Test
    fun `a stop writes every vital since its own start, each with its type`() {
        // before the screen: none of it counts
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms)
        block(durationMs = 300L)
        collector.onDispatchDelay(250L)
        moment(FocalOutcome.Settled, durationMs = 100L, reported = false)
        start(activityScreen)

        frame(jankNanos = 0L, expectedFrames = 1) // ends the stuck run from before the screen
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))
        collector.onDispatchDelay(30L)
        // two seconds after the janky frame before the screen, so it's in a group of its own
        frame(jankNanos = 50.ms, expectedFrames = 4, stuckNanos = 50.ms, vsyncNanos = 2_000.ms)
        block(durationMs = 120L)
        endMoment(FocalOutcome.Interrupted, durationMs = 300L, reported = true)
        moment(FocalOutcome.Timeout, durationMs = 6_000L, reported = false)
        moment(FocalOutcome.Settled, durationMs = 200L, reported = false)

        assertEquals(
            mapOf(
                // the vitals any period has
                EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES to 3L,
                EmbScreenVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES to 5L,
                EmbScreenVitalsAttributes.SMOOTHNESS_NORMALIZED_DROPPED_FRAMES to referenceFrames(50.ms),
                EmbScreenVitalsAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES to 3L,
                EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS to 50L,
                EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS to 120L,
                EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT to 1L,
                EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS to 120L,
                EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS to 30L,
                // the screen's focal moments
                EmbScreenVitalsAttributes.SMOOTHNESS_SETTLED_FOCAL_MOMENTS to 1L,
                EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS to 1L,
                EmbScreenVitalsAttributes.SMOOTHNESS_TIMEOUT_FOCAL_MOMENTS to 1L,
                EmbScreenVitalsAttributes.SMOOTHNESS_SUCCESSFUL_FOCAL_MOMENTS to 2L,
                EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_NORMALIZED_DROPPED_FRAMES to referenceFrames(50.ms),
                EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_DURATION_MS to 6_500L,
                EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_MOMENT_DURATIONS to "1,1,0,0,0,1",
            ),
            stop(activityScreen),
        )
    }

    @Test
    fun `an Activity screen and a navigation screen open together each get their own totals, by tag`() {
        start(activityScreen)
        frame(jankNanos = 0L, expectedFrames = 1)
        start(navigationScreen, ScreenSource.Navigation)
        frame(jankNanos = 0L, expectedFrames = 1)

        assertEquals(1L, stop(navigationScreen, ScreenSource.Navigation)[EmbScreenVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
        assertEquals(2L, stop(activityScreen)[EmbScreenVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
    }

    @Test
    fun `a stop with no start or no tag writes nothing, and nor does a screen with nothing to count`() {
        frame(jankNanos = 100.ms, expectedFrames = 7)
        assertTrue("no start", stop(activityScreen).isEmpty())

        start(screenTag = null)
        frame(jankNanos = 0L, expectedFrames = 1)
        assertTrue("no tag to line the stop up with its start", stop(screenTag = null).isEmpty())

        start(activityScreen)
        assertTrue("zero totals and an empty histogram are left off", stop(activityScreen).isEmpty())
    }

    @Test
    fun `a stuck run or block before the screen started isn't its longest`() {
        repeat(3) { frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms) } // a 300ms run
        frame(jankNanos = 0L, expectedFrames = 1)
        block(durationMs = 300L)
        start(activityScreen)

        frame(jankNanos = 50.ms, expectedFrames = 4, stuckNanos = 50.ms)
        block(durationMs = 120L)
        block(durationMs = 80L)

        val written = stop(activityScreen)
        assertEquals(50L, written[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS])
        assertEquals(120L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS])
        assertEquals(200L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS])
        assertEquals(2L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT])
    }

    @Test
    fun `many screens started and stopped under a long-lived screen leave its stamps valid`() {
        start(activityScreen)
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms)
        block(durationMs = 150L)
        collector.onDispatchDelay(90L)

        repeat(20) {
            val screen = Any()
            start(screen, ScreenSource.Navigation)
            frame(jankNanos = 0L, expectedFrames = 1) // ends the run, so each navigation screen sees none
            stop(screen, ScreenSource.Navigation)
        }

        val written = stop(activityScreen)
        assertEquals(100L, written[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS])
        assertEquals(150L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS])
        assertEquals(90L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS])
    }

    @Test
    fun `a closed writer writes nothing`() {
        start(activityScreen)
        frame(jankNanos = 0L, expectedFrames = 1)
        writer.close()

        assertTrue(stop(activityScreen).isEmpty())
    }

    private fun start(screenTag: Any?, source: ScreenSource = ScreenSource.Activity) =
        eventBus.emit(ScreenStart.KEY, ScreenStart("screen", source, SCREEN_ID, timestampMs = 0L, screenTag = screenTag))

    /** Stops the screen, returning what was written on its stop event. */
    private fun stop(screenTag: Any?, source: ScreenSource = ScreenSource.Activity): Map<String, Any> {
        val stop = ScreenStop(source, SCREEN_ID, timestampMs = 0L, ScreenStop.Reason.Navigated, screenTag = screenTag)
        eventBus.emit(ScreenStop.KEY, stop)
        return stop.writtenAttributes()
    }

    private fun frame(jankNanos: Long, expectedFrames: Int, stuckNanos: Long = 0L, vsyncNanos: Long = 0L) =
        collector.onFrame(vsyncNanos = vsyncNanos, frameDispatchNanos = vsyncNanos, jankNanos, stuckNanos, expectedFrames)

    private fun block(durationMs: Long) = eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))

    private fun moment(outcome: FocalOutcome, durationMs: Long, reported: Boolean) {
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))
        endMoment(outcome, durationMs, reported)
    }

    private fun endMoment(outcome: FocalOutcome, durationMs: Long, reported: Boolean) = eventBus.emit(
        FocalMomentEnd.KEY,
        FocalMomentEnd(FocalMomentType.Interaction, outcome, 0L, 0L, durationMs.ms, reported),
    )

    /** [jankNanos] in 60fps reference frames, as the collector computes it. */
    private fun referenceFrames(jankNanos: Long): Double = jankNanos / VitalsTotals.REFERENCE_FRAME_NANOS

    private val Int.ms: Long get() = this * 1_000_000L
    private val Long.ms: Long get() = this * 1_000_000L

    private companion object {
        const val SCREEN_ID = 1
    }
}
