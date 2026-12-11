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
    private val collector = VitalsCollector(eventBus)
    private val tracker = FakeFocalMomentTracker()
    private val capture = SmoothnessCapture(
        eventBus = eventBus,
        collector = collector,
        reportDroppedFramesPerSecond = 10,
        tracker = tracker,
    ).apply { subscribe() }

    @Test
    fun `on-time frames neither mark nor back-date the moment`() {
        start()
        frame(jankNanos = 0)
        frame(jankNanos = 0)
        end()

        assertTrue(tracker.marks == 0 && tracker.backdates.isEmpty())
    }

    @Test
    fun `a moment whose worst group stays under the threshold isn't marked`() {
        start()
        frame(jankNanos = 100 * NANOS_PER_MS) // 6 reference frames
        frame(jankNanos = 0)
        end()

        assertEquals(0, tracker.marks)
    }

    @Test
    fun `a moment whose worst group reaches the threshold is marked once`() {
        start()
        repeat(3) { frame(jankNanos = 100 * NANOS_PER_MS) } // 6, then 12, then 18 frames
        end()

        assertEquals(1, tracker.marks)
    }

    @Test
    fun `each moment is marked on its own`() {
        start()
        frame(jankNanos = 200 * NANOS_PER_MS) // 12 reference frames
        end()
        start()
        frame(jankNanos = 200 * NANOS_PER_MS, vsyncMs = 2_000) // a new group of 12
        end()

        assertEquals(2, tracker.marks)
    }

    @Test
    fun `jank more than a second before the moment doesn't mark it`() {
        frame(jankNanos = 500 * NANOS_PER_MS) // 30 frames, before the moment
        start()
        frame(jankNanos = 50 * NANOS_PER_MS, vsyncMs = 2_000) // a new group of 3
        end()

        assertEquals(0, tracker.marks)
    }

    @Test
    fun `a janky frame in a group already in progress back-dates the moment to the group's start, and counts it in full`() {
        frame(jankNanos = 100 * NANOS_PER_MS, vsyncMs = 500, dispatchMs = 300) // before the moment
        start()
        frame(jankNanos = 100 * NANOS_PER_MS, vsyncMs = 800, dispatchMs = 700) // the group is now 12 reference frames
        end()

        assertEquals(listOf(300 * NANOS_PER_MS), tracker.backdates)
        assertEquals(1, tracker.marks)
    }

    @Test
    fun `frames outside a focal moment neither mark nor back-date`() {
        frame(jankNanos = 1_000 * NANOS_PER_MS) // before any moment
        start()
        end()
        frame(jankNanos = 1_000 * NANOS_PER_MS, vsyncMs = 2_000) // after it ended

        assertTrue(tracker.marks == 0 && tracker.backdates.isEmpty())
    }

    @Test
    fun `a closed capture ignores focal moments`() {
        capture.close()
        start()
        frame(jankNanos = 1_000 * NANOS_PER_MS)
        end()

        assertTrue(tracker.marks == 0 && tracker.backdates.isEmpty())
    }

    private fun start() = eventBus.emit(
        FocalMomentStart.KEY,
        FocalMomentStart(0L, 0L, FocalMomentStart.NO_INPUT, FocalMomentStart.NO_INPUT),
    )

    /** Delivers a frame to the collector and then the capture, in the data source's listener order. */
    private fun frame(jankNanos: Long, vsyncMs: Long = 0L, dispatchMs: Long = vsyncMs) {
        listOf(collector, capture).forEach { listener ->
            listener.onFrame(vsyncMs * NANOS_PER_MS, dispatchMs * NANOS_PER_MS, jankNanos, stuckNanos = 0L, expectedFrames = 1)
        }
    }

    private fun end() = eventBus.emit(
        FocalMomentEnd.KEY,
        FocalMomentEnd(FocalMomentType.Interaction, FocalOutcome.Settled, 0L, 0L, 100 * NANOS_PER_MS, reported = false),
    )

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
