package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Red-team reproduction of F22: isolated janky frames sum into one stuck run.
 */
internal class RedTeamVitalsCollectorTest {
    private val collector = VitalsCollector(EventBus(FakeErrorHandler())).apply { subscribe() }
    private var vsyncNanos = 0L

    @Test
    fun `F22 two janky frames ten seconds apart are separate stuck runs on one screen`() {
        val screenA = collector.snapshot()
        stuckFrame(afterMs = 1_000L)
        stuckFrame(afterMs = 10_000L)

        assertEquals(200, collector.stuckRunMs.takeMax(screenA.longestStuckStamp))
        collector.groupDroppedFramesMax.takeMax(screenA.worstGroupStamp)
        collector.blockMs.takeMax(screenA.longestBlockStamp)
    }

    @Test
    fun `F22 a stuck run is not carried over to the next screen`() {
        val screenA = collector.snapshot()
        stuckFrame(afterMs = 1_000L)
        stuckFrame(afterMs = 10_000L)
        val screenB = collector.snapshot()
        stuckFrame(afterMs = 10_000L)

        assertEquals("screen B", 200, collector.stuckRunMs.takeMax(screenB.longestStuckStamp))
        collector.stuckRunMs.takeMax(screenA.longestStuckStamp)
    }

    @Test
    fun `control F22 an on-time frame between two janky frames ends the run`() {
        val screen = collector.snapshot()
        stuckFrame(afterMs = 1_000L)
        onTimeFrame(afterMs = 10_000L)
        stuckFrame(afterMs = 10_000L)

        assertEquals(200, collector.stuckRunMs.takeMax(screen.longestStuckStamp))
    }

    private fun stuckFrame(afterMs: Long) {
        vsyncNanos += afterMs * NANOS_PER_MS
        collector.onFrame(
            vsyncNanos = vsyncNanos,
            frameDispatchNanos = vsyncNanos - 200 * NANOS_PER_MS,
            jankNanos = 183 * NANOS_PER_MS,
            stuckNanos = 200 * NANOS_PER_MS,
            expectedFrames = 13,
        )
    }

    private fun onTimeFrame(afterMs: Long) {
        vsyncNanos += afterMs * NANOS_PER_MS
        collector.onFrame(vsyncNanos, vsyncNanos, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 1)
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
