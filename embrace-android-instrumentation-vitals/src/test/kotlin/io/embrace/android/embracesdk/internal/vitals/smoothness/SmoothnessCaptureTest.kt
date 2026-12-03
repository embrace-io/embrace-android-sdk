package io.embrace.android.embracesdk.internal.vitals.smoothness

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.fake.FakeFocalMomentTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SmoothnessCaptureTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val emitted = mutableListOf<SmoothnessResult>()
    private val capture = SmoothnessCapture(
        eventBus = eventBus,
        emit = emitted::add,
        tracker = FakeFocalMomentTracker(idleThresholdMs = 150L, heldIdleThresholdMs = 600L),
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

    private fun frame(jankNanos: Long) =
        capture.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos, stuckNanos = 0L, expectedFrames = 1)

    /** Ends the moment, which started at [startEpochMs] on the wall clock and ran for [durationMs]. */
    private fun end(outcome: FocalOutcome, startEpochMs: Long, durationMs: Long) {
        val end = FocalMomentEnd(
            type = FocalMomentType.Interaction,
            outcome = outcome,
            startUptimeNanos = 0L,
            startEpochMs = startEpochMs,
            endUptimeNanos = durationMs * NANOS_PER_MS,
            reported = true,
        )
        eventBus.emit(FocalMomentEnd.KEY, end)
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
