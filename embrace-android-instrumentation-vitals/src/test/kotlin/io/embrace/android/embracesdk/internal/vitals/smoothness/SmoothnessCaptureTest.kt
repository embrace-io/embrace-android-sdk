package io.embrace.android.embracesdk.internal.vitals.smoothness

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.fake.FakeFocalMomentTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SmoothnessCaptureTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val emitted = mutableListOf<SmoothnessResult>()
    private val collector = VitalsCollector(eventBus)
    private val tracker = FakeFocalMomentTracker(idleThresholdMs = 150L, heldIdleThresholdMs = 600L)
    private val capture = SmoothnessCapture(
        eventBus = eventBus,
        emit = emitted::add,
        collector = collector,
        reportDroppedFramesPerSecond = 10,
        tracker = tracker,
        jankHeuristicMultiplier = 2.5,
    ).apply { subscribe() }

    @Test
    fun `normalizes jank to 60fps reference frames per the SMOOTHNESS doc examples`() {
        start()
        // one dropped 120Hz frame (8.33ms) -> 0.5
        frame(jankNanos = 1_000_000_000L / 120)
        // one dropped 30Hz frame (33.33ms) -> 2.0
        frame(jankNanos = 1_000_000_000L / 30)
        // a one-second frame on a 30Hz display -> ~60
        frame(jankNanos = 1_000_000_000L)
        end(FocalOutcome.Settled, startEpochMs = 1_000, durationMs = 1_100)

        val result = emitted.single()
        // 0.5 + 2.0 + 60.0
        assertEquals(62.5, result.normalizedDroppedFrames, 0.01)
        assertEquals(FocalOutcome.Settled, result.outcome)
        assertEquals(1_000L, result.startTimeMs)
        assertEquals(1_100L, result.durationMs)
        assertEquals(3, result.frameCount)
        assertEquals(150L, result.idleThresholdMs)
        assertEquals(600L, result.heldIdleThresholdMs)
        assertEquals(2.5, result.jankHeuristicMultiplier, 0.0)
    }

    @Test
    fun `on-time frames contribute zero dropped frames`() {
        start()
        frame(0)
        frame(0)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 10)

        val result = emitted.single()
        assertEquals(0.0, result.normalizedDroppedFrames, 0.0)
        assertEquals(0, result.worstGroupDroppedFrames)
        assertEquals(0, result.longestStuckMs)
        assertTrue("on-time frames neither mark nor back-date the moment", tracker.marks == 0 && tracker.backdates.isEmpty())
    }

    @Test
    fun `a moment whose worst group stays under the threshold isn't marked, and unreported emits nothing`() {
        start()
        frame(jankNanos = 100 * NANOS_PER_MS) // 6 reference frames
        frame(jankNanos = 0)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 200, reported = false)

        assertEquals(0, tracker.marks)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun `a moment whose worst group reaches the threshold is marked once, and its span carries the group and longest stuck run`() {
        start()
        repeat(3) { frame(jankNanos = 100 * NANOS_PER_MS, stuckNanos = 100 * NANOS_PER_MS) } // 6, then 12, then 18 frames
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 400)

        assertEquals(1, tracker.marks)
        val result = emitted.single()
        assertEquals(18, result.worstGroupDroppedFrames)
        assertEquals(300, result.longestStuckMs)
    }

    @Test
    fun `jank more than a second before the moment doesn't mark it`() {
        frame(jankNanos = 500 * NANOS_PER_MS) // 30 frames, before the moment
        start()
        frame(jankNanos = 50 * NANOS_PER_MS, vsyncMs = 2_000) // a new group of 3
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 100, reported = false)

        assertEquals(0, tracker.marks)
    }

    @Test
    fun `a janky frame in a group already in progress back-dates the moment to the group's start, and counts it in full`() {
        frame(jankNanos = 100 * NANOS_PER_MS, vsyncMs = 500, dispatchMs = 300) // before the moment
        start()
        frame(jankNanos = 100 * NANOS_PER_MS, vsyncMs = 800, dispatchMs = 700)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 300)

        assertEquals(listOf(300 * NANOS_PER_MS), tracker.backdates)
        assertEquals(1, tracker.marks)
        assertEquals(12, emitted.single().worstGroupDroppedFrames)
    }

    @Test
    fun `a focal moment with no frames is not a smoothness signal and emits nothing`() {
        start()
        // e.g. a tap with no visual change: the focal moment opened and closed without a redraw
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 100)

        assertEquals(0, emitted.size)
    }

    @Test
    fun `a single frame is enough to emit`() {
        start()
        frame(jankNanos = 0)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 100)

        assertEquals(1, emitted.size)
    }

    @Test
    fun `resets accumulators between focal moments`() {
        start()
        frame(1_000_000_000L)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 1)

        start()
        frame(0)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 1)

        val second = emitted.last()
        assertEquals(0.0, second.normalizedDroppedFrames, 0.0)
    }

    @Test
    fun `frames outside a focal moment are ignored`() {
        frame(1_000_000_000L) // before any moment
        start()
        frame(0)
        end(FocalOutcome.Interrupted, startEpochMs = 0, durationMs = 1)
        frame(1_000_000_000L) // after it ended

        val result = emitted.single()
        assertEquals(1, result.frameCount)
        assertEquals(0.0, result.normalizedDroppedFrames, 0.0)
        assertEquals(FocalOutcome.Interrupted, result.outcome)
    }

    @Test
    fun `a closed capture ignores focal moments`() {
        capture.close()
        start()
        frame(0)
        end(FocalOutcome.Settled, startEpochMs = 0, durationMs = 1)

        assertTrue(emitted.isEmpty())
    }

    private fun start() = eventBus.emit(
        FocalMomentStart.KEY,
        FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT),
    )

    /** Delivers a frame to the collector and then the capture, in the data source's listener order. */
    private fun frame(jankNanos: Long, stuckNanos: Long = 0L, vsyncMs: Long = 0L, dispatchMs: Long = vsyncMs) {
        listOf(collector, capture).forEach { listener ->
            listener.onFrame(vsyncMs * NANOS_PER_MS, dispatchMs * NANOS_PER_MS, jankNanos, stuckNanos, expectedFrames = 1)
        }
    }

    /** Ends the moment, which started at [startEpochMs] on the wall clock and ran for [durationMs]. */
    private fun end(outcome: FocalOutcome, startEpochMs: Long, durationMs: Long, reported: Boolean = true) {
        val end = FocalMomentEnd(
            type = FocalMomentType.Interaction,
            outcome = outcome,
            startUptimeNanos = 0L,
            startEpochMs = startEpochMs,
            endUptimeNanos = durationMs * NANOS_PER_MS,
            reported = reported,
        )
        eventBus.emit(FocalMomentEnd.KEY, end)
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
