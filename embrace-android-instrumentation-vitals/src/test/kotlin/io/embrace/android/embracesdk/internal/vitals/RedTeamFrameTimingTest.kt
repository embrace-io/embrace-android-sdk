package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.FrameMetricsBuilder
import java.time.Duration

/**
 * Red-team reproduction, expected to FAIL at 618d0b782 (API 26+).
 *
 * Belongs at: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/
 * Run with:   copy into the module, then ./gradlew verify --continue (the only Gradle run the repository's AGENTS.md allows)
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamFrameTimingTest {

    /**
     * FrameListener's doc: "[vsyncNanos] is its vsync — when it became visible to the user; [frameDispatchNanos] is when the
     * rendering engine first dispatched work to build it".
     *
     * The platform's FrameMetrics.VSYNC_TIMESTAMP is the frame time its callbacks and drawing ran with, the start of the frame, and
     * TOTAL_DURATION is measured from INTENDED_VSYNC_TIMESTAMP. For a frame that stalls inside its own layout or draw, both
     * timestamps are the frame's start, so it becomes visible at start + TOTAL_DURATION, which is also what
     * VitalsFrameMetricsListener computes as `endNanos` for its own jank maths.
     */
    @Test
    fun `F50 a stuck frame is reported as dispatched at its start and visible at its end`() {
        val bus = EventBus(FakeErrorHandler())
        val tracker = FocalMomentTrackerImpl(scheduler = FakeVitalsScheduler(), clock = {
            0L
        }, eventBus = bus).apply { subscribe() }
        val ends = mutableListOf<FocalMomentEnd>()
        bus.addHandler(FocalMomentEnd.KEY, EventHandler { ends += it })
        var reportedVisibleNanos = 0L
        var reportedDispatchNanos = 0L
        val listener = VitalsFrameMetricsListener(
            frameListeners = arrayOf(
                tracker,
                FrameListener { vsyncNanos, frameDispatchNanos, _, _, _ ->
                    reportedVisibleNanos = vsyncNanos
                    reportedDispatchNanos = frameDispatchNanos
                },
            ),
            frameMetricsStrategy = FrameMetricsStrategy.create(refreshIntervalNanos = 16_666_667L),
            errors = OnceUiCallbackErrorTracker(FakeErrorHandler()),
        )
        val window = Robolectric.buildActivity(Activity::class.java).setup().get().window

        // a touch opens a focal moment; the frame drawn for it starts 10ms later and takes 700ms inside the frame
        val touchNanos = SystemClock.uptimeMillis() * NANOS_PER_MS
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        bus.emit(TOUCH_EVENTS, down)
        down.recycle()
        val frameStartNanos = touchNanos + 10 * NANOS_PER_MS
        val frameEndNanos = frameStartNanos + 700 * NANOS_PER_MS
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(710)) // its metrics are delivered once it is on screen
        val frame = FrameMetricsBuilder()
            .setMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP, frameStartNanos)
            .setMetric(FrameMetrics.VSYNC_TIMESTAMP, frameStartNanos)
            .setMetric(FrameMetrics.DRAW_DURATION, frameEndNanos - frameStartNanos) // the total is the sum of the stages
            .build()
        listener.onFrameMetricsAvailable(window, frame, 0)
        bus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 0L, ScreenStop.Reason.Hidden, screenTag = null))

        val moment = ends.single()
        val observed = "frame dispatched at +${(reportedDispatchNanos - touchNanos) / NANOS_PER_MS}ms, visible at " +
            "+${(reportedVisibleNanos - touchNanos) / NANOS_PER_MS}ms; moment window +" +
            "${(moment.startUptimeNanos - touchNanos) / NANOS_PER_MS}ms to +${(moment.endUptimeNanos - touchNanos) / NANOS_PER_MS}ms" +
            " (touch at +0ms, frame really on screen from +10ms to +710ms)"
        assertEquals(observed, frameStartNanos, reportedDispatchNanos)
        assertEquals(observed, frameEndNanos, reportedVisibleNanos)
    }

    /**
     * The same frame, read straight from the strategy that the listener uses: dispatch is where the frame's work began.
     */
    @Test
    fun `F50 the strategy dispatches a stuck frame at its start`() {
        val strategy = FrameMetricsStrategy.create(refreshIntervalNanos = 16_666_667L)
        val frameStartNanos = 10 * NANOS_PER_MS
        val frame = FrameMetricsBuilder()
            .setMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP, frameStartNanos)
            .setMetric(FrameMetrics.VSYNC_TIMESTAMP, frameStartNanos)
            .setMetric(FrameMetrics.DRAW_DURATION, 700 * NANOS_PER_MS)
            .build()

        assertEquals(
            "VSYNC_TIMESTAMP=+10ms, TOTAL_DURATION=700ms, dispatch reported at ${strategy.frameDispatchNanos(frame) / NANOS_PER_MS}ms",
            frameStartNanos,
            strategy.frameDispatchNanos(frame),
        )
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
