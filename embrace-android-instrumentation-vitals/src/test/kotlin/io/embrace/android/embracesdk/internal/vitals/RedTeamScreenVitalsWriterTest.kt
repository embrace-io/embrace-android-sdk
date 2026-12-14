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
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Red-team cases for C10 (screen vitals on `screen_stop`) and C11 (the collector), on the real [VitalsCollector] and
 * [ScreenVitalsWriter]. Belongs beside `ScreenVitalsWriterTest`.
 */
internal class RedTeamScreenVitalsWriterTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val collector = VitalsCollector(eventBus).apply { subscribe() }
    private val writer = ScreenVitalsWriter(eventBus, collector).apply { subscribe() }

    /**
     * V17 for Activity screens. A tap that leaves an Activity opens a moment, which the Activity's stop interrupts. The writer reads
     * the totals while it handles the stop on the main thread; the tracker only hops onto the Vitals thread there, so the moment's
     * end is delivered after. The next Activity's start comes later still (after its onCreate and onStart), so its snapshot already
     * holds the moment. `ScreenVitalsWriter`'s class doc says the moment "lands on the screen snapshotted next".
     */
    @Test
    fun `a moment an Activity's stop interrupts is counted on that screen or on the next`() {
        val first = Any()
        val second = Any()
        start(first)
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))

        val firstStop = stop(first) // main thread: the writer reads the totals here
        endMoment(FocalOutcome.Interrupted, durationMs = 40L) // Vitals thread: MSG_SCREEN_CHANGE handled
        start(second) // main thread, once the next Activity reaches (pre-)resume
        val secondStop = stop(second)

        val counted = listOf(firstStop, secondStop).sumOf {
            it[EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS]?.toLong() ?: 0L
        }
        assertEquals("the interrupted moment is counted on one of the two screens", 1L, counted)
    }

    /**
     * V17 for a settled moment whose end is held back: with no frame or touch after it settles, its end is only emitted when the
     * screen stop arrives, again after the writer has read the totals.
     */
    @Test
    fun `a settled moment whose end is held until the screen stops is counted on that screen or on the next`() {
        val first = Any()
        val second = Any()
        start(first)
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT))

        val firstStop = stop(first)
        endMoment(FocalOutcome.Settled, durationMs = 300L)
        start(second)
        val secondStop = stop(second)

        val counted = listOf(firstStop, secondStop).sumOf {
            it[EmbScreenVitalsAttributes.SMOOTHNESS_SETTLED_FOCAL_MOMENTS]?.toLong() ?: 0L
        }
        assertEquals("the settled moment is counted on one of the two screens", 1L, counted)
    }

    /**
     * V16 and S5 across Activities. A navigation screen stays open while its Activity is paused (NavControllerTracker only stops it
     * on a destination change or when the Activity is destroyed), so another Activity shown on top renders while it is open. The
     * writer's doc: "Writes each screen's vitals totals".
     */
    @Test
    fun `a navigation screen's totals leave out what another Activity rendered while its own Activity was paused`() {
        val firstActivity = Any()
        val destination = Any()
        val secondActivity = Any()
        start(firstActivity)
        start(destination, ScreenSource.Navigation)
        frame(jankNanos = 0L, expectedFrames = 1) // rendered on the destination

        stop(firstActivity) // the first Activity pauses; its destination is not stopped
        start(secondActivity)
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms) // the second Activity's janky frame
        stop(secondActivity)
        start(firstActivity)

        val written = stop(destination, ScreenSource.Navigation)
        assertEquals("only its own frame", "1", written[EmbScreenVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
        assertNull("no dropped frames of its own", written[EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES])
        assertNull("no stuck run of its own", written[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS])
    }

    /**
     * V24 at the screen level. Eight screens are open at once (for instance an Activity screen and the navigation screens of seven
     * live Activities, which stay open until each Activity is destroyed), one more than a `MaxBuffer` holds. The oldest screen's
     * stamps are evicted. The writer's comment says its stop then reads "-1 if the stamp was evicted", but `setNonZero` drops
     * anything not above zero, so the stop says nothing where the screen did have a stuck run.
     */
    @Test
    fun `a screen whose stamps were evicted does not read as a screen with no stuck run`() {
        val oldest = Any()
        start(oldest)
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms) // the oldest screen's 100ms stuck run
        repeat(7) { start(Any(), ScreenSource.Navigation) }

        val written = stop(oldest)
        assertEquals("6", written[EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES])
        assertEquals(
            "the longest stuck run, or a value that says it is unknown",
            "100",
            written[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS],
        )
    }

    /**
     * V26. A second start for a tag with no stop between frees the first start's stamps, so repeated starts never evict a
     * long-lived screen.
     */
    @Test
    fun `repeated starts for one tag with no stop between leave a long-lived screen's stamps valid`() {
        val longLived = Any()
        val restarted = Any()
        start(longLived)
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms)
        repeat(20) { start(restarted, ScreenSource.Navigation) }

        assertEquals("100", stop(longLived)[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS])
    }

    /**
     * V32. Closing the writer frees the stamps of the screens still open. A stamp older than those screens' is held throughout: were
     * the screens' stamps still held, the six stamps taken after the close would evict it, as the oldest.
     */
    @Test
    fun `closing the writer frees the stamps of open screens`() {
        val held = collector.stuckRunMs.stamp()
        frame(jankNanos = 100.ms, expectedFrames = 7, stuckNanos = 100.ms)
        repeat(6) { start(Any()) } // with the held stamp, every slot is now claimed
        writer.close()

        val fresh = List(6) { collector.stuckRunMs.stamp() }
        assertEquals("the held stamp was not evicted to make room", 100, collector.stuckRunMs.takeMax(held))
        fresh.forEach { collector.stuckRunMs.takeMax(it) }
    }

    private fun start(screenTag: Any?, source: ScreenSource = ScreenSource.Activity) =
        eventBus.emit(ScreenStart.KEY, ScreenStart("screen", source, SCREEN_ID, timestampMs = 0L, screenTag = screenTag))

    /** Stops the screen, returning what was written on its stop event. */
    private fun stop(screenTag: Any?, source: ScreenSource = ScreenSource.Activity): Map<String, String> {
        val stop = ScreenStop(source, SCREEN_ID, timestampMs = 0L, ScreenStop.Reason.Hidden, screenTag = screenTag)
        eventBus.emit(ScreenStop.KEY, stop)
        return stop.writtenAttributes()
    }

    private fun frame(jankNanos: Long, expectedFrames: Int, stuckNanos: Long = 0L) =
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos, stuckNanos, expectedFrames)

    private fun endMoment(outcome: FocalOutcome, durationMs: Long) = eventBus.emit(
        FocalMomentEnd.KEY,
        FocalMomentEnd(FocalMomentType.Interaction, outcome, 0L, 0L, durationMs * 1_000_000L, false),
    )

    private val Int.ms: Long get() = this * 1_000_000L

    private companion object {
        const val SCREEN_ID = 1
    }
}
