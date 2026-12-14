package io.embrace.android.embracesdk.internal.vitals.focalmoment

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.TOUCH_EVENTS
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessCapture
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reproduces a missed defect: when a severe janky frame starts inside an open focal moment and
 * completes at or past [FocalMomentTrackerImpl.timeoutMs], `tracker.onFrame` runs before
 * `collector` and `smoothness` (per `VitalsDataSource.frameListeners`), ending the moment as
 * `Timeout` before the stall is counted or marks the moment.
 *
 * Belongs at:
 * embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/focalmoment/RedTeamTimeoutStallFrameTest.kt
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamTimeoutStallFrameTest {

    @Test
    fun `a stall frame that starts inside a focal moment and crosses timeoutMs is counted and marks the moment`() {
        val scheduler = FakeVitalsScheduler()
        val eventBus = EventBus(FakeErrorHandler())
        val emitted = mutableListOf<SmoothnessResult>()

        val tracker = FocalMomentTrackerImpl(
            scheduler = scheduler,
            clock = { 0L },
            eventBus = eventBus,
            timeoutMs = 5_000L,
        ).apply { subscribe() }
        val collector = VitalsCollector(eventBus).apply { subscribe() }
        val smoothness = SmoothnessCapture(
            eventBus = eventBus,
            emit = emitted::add,
            collector = collector,
            reportDroppedFramesPerSecond = 10,
            tracker = tracker,
        ).apply { subscribe() }

        val frameListeners = arrayOf<FrameListener>(tracker, collector, smoothness)
        val before = collector.snapshotTotalsOnly()

        val startMs = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(startMs, startMs, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        val up = MotionEvent.obtain(startMs, startMs, MotionEvent.ACTION_UP, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, down)
        eventBus.emit(TOUCH_EVENTS, up)
        down.recycle()
        up.recycle()

        // Smooth scrolling until 4000ms, then a 1500ms stall frame dispatched at 4000ms completing at 5500ms.
        val startNanos = startMs * 1_000_000L
        for (listener in frameListeners) {
            listener.onFrame(
                vsyncNanos = startNanos + 4_000L * 1_000_000L,
                frameDispatchNanos = startNanos + 3_984L * 1_000_000L,
                jankNanos = 0L,
                stuckNanos = 0L,
                expectedFrames = 1,
            )
        }
        for (listener in frameListeners) {
            listener.onFrame(
                vsyncNanos = startNanos + 5_500L * 1_000_000L,
                frameDispatchNanos = startNanos + 4_000L * 1_000_000L,
                jankNanos = 1_467L * 1_000_000L,
                stuckNanos = 1_500L * 1_000_000L,
                expectedFrames = 90,
            )
        }

        val totals = collector.totalsSince(before)
        assertEquals("the moment timed out", 1L, totals.timeoutMoments)
        assertEquals(
            "a 1500ms stall frame inside the moment must not be counted as a successful moment",
            0L,
            totals.successfulMoments,
        )
        assertTrue("focal jank must include the stall frame", totals.focalJankNanos > 0L)
        assertEquals("the stall must emit a smoothness span", 1, emitted.size)
    }
}
