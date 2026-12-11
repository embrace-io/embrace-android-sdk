package io.embrace.android.embracesdk.internal.vitals.responsiveness

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.fake.FakeFocalMomentTracker
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class InteractionResponsivenessCaptureTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val emitted = mutableListOf<InteractionResponsivenessResult>()
    private val tracker = FakeFocalMomentTracker()
    private val collector = VitalsCollector(eventBus)
    private val capture = InteractionResponsivenessCapture(
        eventBus = eventBus,
        emit = emitted::add,
        collector = collector,
        blockThresholdMs = 50L,
        probeIntervalMs = 16L,
        reportMs = 200L,
        tracker = tracker,
    ).apply { subscribe() }

    @Test
    fun `a touch-down opened moment starts at the touch-down, with its dispatch delay, which the collector gets too`() {
        val dispatchDelays = collector.dispatchDelayMs.stamp()
        // the touch-down occurred at 1000 and was processed at 1030; the moment opened at 1040 (epoch 5_000) and ended at 1140
        start(openedMs = 1_040, openedEpochMs = 5_000, inputEventMs = 1_000, inputProcessedMs = 1_030)
        end(FocalOutcome.Settled, windowStartMs = 1_040, windowStartEpochMs = 5_000, endMs = 1_140)

        val result = emitted.single()
        assertEquals(30L, result.dispatchDelayMs)
        assertEquals(30, collector.dispatchDelayMs.takeMax(dispatchDelays))
        assertEquals("the touch-down is 40ms before the window start", 4_960L, result.startTimeMs)
        assertEquals("from the touch-down to the end", 140L, result.durationMs)
        assertEquals(FocalOutcome.Settled, result.outcome)
        assertEquals(50L, result.blockThresholdMs)
        assertEquals(16L, result.probeIntervalMs)
    }

    @Test
    fun `a touch-down stamped after its processing has no dispatch delay and starts at its processing`() {
        // e.g. an injected event with a future event time
        start(openedMs = 1_000, openedEpochMs = 5_000, inputEventMs = 1_050, inputProcessedMs = 1_000)
        end(FocalOutcome.Interrupted, windowStartMs = 1_000, windowStartEpochMs = 5_000, endMs = 1_000)

        val result = emitted.single()
        assertEquals(0L, result.dispatchDelayMs)
        assertEquals(5_000L, result.startTimeMs)
        assertEquals("never negative", 0L, result.durationMs)
    }

    @Test
    fun `a moment no touch-down opened has no dispatch delay and spans the end's window`() {
        start(openedMs = 1_000, openedEpochMs = 5_000, inputEventMs = 900, inputProcessedMs = 930)
        end(FocalOutcome.Settled, windowStartMs = 1_000, windowStartEpochMs = 5_000, endMs = 1_100)
        val dispatchDelays = collector.dispatchDelayMs.stamp()
        // a touch move opened this one, and a frame in flight back-dated its window 20ms
        start(openedMs = 2_000, openedEpochMs = 6_000)
        end(FocalOutcome.Interrupted, windowStartMs = 1_980, windowStartEpochMs = 5_980, endMs = 2_050)

        val moved = emitted.last()
        assertNull("the earlier touch-down doesn't leak into a moment it didn't open", moved.dispatchDelayMs)
        assertEquals("nor reports a dispatch delay to the collector", 0, collector.dispatchDelayMs.takeMax(dispatchDelays))
        assertEquals(5_980L, moved.startTimeMs)
        assertEquals(70L, moved.durationMs)
        assertEquals(FocalOutcome.Interrupted, moved.outcome)
    }

    @Test
    fun `each moment counts only its own blocks, and starts with none`() {
        start(openedMs = 0, openedEpochMs = 0)
        block(60L)
        block(120L)
        end(FocalOutcome.Settled, windowStartMs = 0, windowStartEpochMs = 0, endMs = 10)
        start(openedMs = 20, openedEpochMs = 0)
        end(FocalOutcome.Settled, windowStartMs = 20, windowStartEpochMs = 0, endMs = 30)

        val (blocked, unblocked) = emitted
        assertEquals(120L, blocked.longestBlockMs)
        assertEquals(180L, blocked.totalBlockedMs)
        assertEquals(2, blocked.blockCount)
        assertEquals(0L, unblocked.longestBlockMs)
        assertEquals(0L, unblocked.totalBlockedMs)
        assertEquals(0, unblocked.blockCount)
    }

    @Test
    fun `a block or dispatch delay of at least the report threshold marks the moment`() {
        start(openedMs = 0, openedEpochMs = 0, inputEventMs = 0, inputProcessedMs = 199)
        block(199L)
        assertEquals("under the threshold", 0, tracker.marks)

        block(200L)
        assertEquals("a block at the threshold", 1, tracker.marks)

        start(openedMs = 1_000, openedEpochMs = 0, inputEventMs = 800, inputProcessedMs = 1_000)
        assertEquals("a dispatch delay at the threshold", 2, tracker.marks)
    }

    @Test
    fun `an unreported moment emits nothing`() {
        start(openedMs = 0, openedEpochMs = 0)
        block(60L)
        end(FocalOutcome.Settled, windowStartMs = 0, windowStartEpochMs = 0, endMs = 10, reported = false)

        assertTrue(emitted.isEmpty())
    }

    @Test
    fun `a closed capture ignores focal moments`() {
        capture.close()
        start(openedMs = 0, openedEpochMs = 0)
        block(60L)
        end(FocalOutcome.Settled, windowStartMs = 0, windowStartEpochMs = 0, endMs = 10)

        assertTrue(emitted.isEmpty())
    }

    private fun start(
        openedMs: Long,
        openedEpochMs: Long,
        inputEventMs: Long = FocalMomentStart.NO_INPUT,
        inputProcessedMs: Long = FocalMomentStart.NO_INPUT,
    ) = eventBus.emit(
        FocalMomentStart.KEY,
        FocalMomentStart(openedMs * NANOS_PER_MS, openedEpochMs, inputEventMs, inputProcessedMs),
    )

    private fun block(durationMs: Long) = eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))

    private fun end(outcome: FocalOutcome, windowStartMs: Long, windowStartEpochMs: Long, endMs: Long, reported: Boolean = true) {
        val end = FocalMomentEnd(
            type = FocalMomentType.Interaction,
            outcome = outcome,
            startUptimeNanos = windowStartMs * NANOS_PER_MS,
            startEpochMs = windowStartEpochMs,
            endUptimeNanos = endMs * NANOS_PER_MS,
            reported = reported,
        )
        eventBus.emit(FocalMomentEnd.KEY, end)
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
