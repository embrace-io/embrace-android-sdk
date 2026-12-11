package io.embrace.android.embracesdk.internal.vitals.responsiveness

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.fake.FakeFocalMomentTracker
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import org.junit.Assert.assertEquals
import org.junit.Test

internal class InteractionResponsivenessCaptureTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val tracker = FakeFocalMomentTracker()
    private val collector = VitalsCollector(eventBus)
    private val capture = InteractionResponsivenessCapture(
        eventBus = eventBus,
        collector = collector,
        reportMs = 200L,
        tracker = tracker,
    ).apply { subscribe() }

    @Test
    fun `a touch-down opened moment reports its dispatch delay to the collector`() {
        val dispatchDelays = collector.dispatchDelayMs.stamp()
        // the touch-down occurred at 1000 and was processed at 1030
        start(inputEventMs = 1_000, inputProcessedMs = 1_030)

        assertEquals(30, collector.dispatchDelayMs.takeMax(dispatchDelays))
        assertEquals("under the threshold", 0, tracker.marks)
    }

    @Test
    fun `a touch-down stamped after its processing reports no dispatch delay`() {
        val dispatchDelays = collector.dispatchDelayMs.stamp()
        // e.g. an injected event with a future event time
        start(inputEventMs = 1_050, inputProcessedMs = 1_000)

        assertEquals("never negative", 0, collector.dispatchDelayMs.takeMax(dispatchDelays))
    }

    @Test
    fun `a moment no touch-down opened reports no dispatch delay`() {
        val dispatchDelays = collector.dispatchDelayMs.stamp()
        // a touch move opened it
        start()

        assertEquals("nothing sampled", 0, collector.dispatchDelayMs.takeMax(dispatchDelays))
        assertEquals(0, tracker.marks)
    }

    @Test
    fun `a block or dispatch delay of at least the report threshold marks the moment`() {
        start(inputEventMs = 0, inputProcessedMs = 199)
        block(199L)
        assertEquals("under the threshold", 0, tracker.marks)

        block(200L)
        assertEquals("a block at the threshold", 1, tracker.marks)

        start(inputEventMs = 800, inputProcessedMs = 1_000)
        assertEquals("a dispatch delay at the threshold", 2, tracker.marks)
    }

    @Test
    fun `a closed capture ignores focal moments and blocks`() {
        capture.close()
        val dispatchDelays = collector.dispatchDelayMs.stamp()
        start(inputEventMs = 0, inputProcessedMs = 500)
        block(500L)

        assertEquals(0, tracker.marks)
        assertEquals(0, collector.dispatchDelayMs.takeMax(dispatchDelays))
    }

    private fun start(inputEventMs: Long = FocalMomentStart.NO_INPUT, inputProcessedMs: Long = FocalMomentStart.NO_INPUT) =
        eventBus.emit(FocalMomentStart.KEY, FocalMomentStart(0L, 0L, inputEventMs, inputProcessedMs))

    private fun block(durationMs: Long) = eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))
}
