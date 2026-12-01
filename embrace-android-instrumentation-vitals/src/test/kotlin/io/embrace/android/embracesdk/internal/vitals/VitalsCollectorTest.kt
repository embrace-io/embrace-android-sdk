package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

internal class VitalsCollectorTest {

    private lateinit var eventBus: EventBus
    private lateinit var collector: VitalsCollector

    @Before
    fun setUp() {
        eventBus = EventBus(FakeErrorHandler())
        collector = VitalsCollector(eventBus).apply { subscribe() }
    }

    @Test
    fun `frames and blocks accumulate, and a dropped frame counts every vsync but the one it appeared on as dropped`() {
        frame(jankNanos = 0L, expectedFrames = 1)
        frame(jankNanos = 40.ms, expectedFrames = 3)
        block(durationMs = 120L)
        block(durationMs = 80L)

        assertSnapshot(
            VitalsSnapshot(
                frameCount = 2L,
                expectedFrames = 4L,
                droppedFrames = 2L,
                jankNanos = 40.ms,
                totalBlockedMs = 200L,
                blockCount = 2L,
            ),
            collector.snapshot(),
        )
    }

    @Test
    fun `the totals since a snapshot are only what happened after it`() {
        frame(jankNanos = 100.ms, expectedFrames = 7)
        block(durationMs = 300L)
        val start = collector.snapshot()

        frame(jankNanos = 0L, expectedFrames = 1)
        frame(jankNanos = 20.ms, expectedFrames = 2)
        block(durationMs = 60L)

        assertTotals(
            VitalsTotals(
                frameCount = 2L,
                expectedFrames = 3L,
                droppedFrames = 1L,
                jankNanos = 20.ms,
                totalBlockedMs = 60L,
                blockCount = 1L,
            ),
            collector.totalsSince(start),
        )
    }

    @Test
    fun `normalized dropped frames are jank in 60fps reference frames`() {
        val start = collector.snapshot()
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

        assertEquals(100L, collector.snapshot().totalBlockedMs)
        assertEquals(1L, collector.snapshot().blockCount)
    }

    private fun frame(jankNanos: Long, expectedFrames: Int) {
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = jankNanos, stuckNanos = 0L, expectedFrames = expectedFrames)
    }

    private fun block(durationMs: Long) = eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))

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
}
