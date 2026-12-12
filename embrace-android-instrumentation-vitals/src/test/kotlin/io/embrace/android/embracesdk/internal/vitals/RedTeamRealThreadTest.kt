package io.embrace.android.embracesdk.internal.vitals

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

/**
 * Red-team reproduction, expected to FAIL at 618d0b782.
 *
 * Belongs at: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/
 * Run with:   copy into the module, then ./gradlew verify --continue (the only Gradle run the repository's AGENTS.md allows)
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamRealThreadTest {

    /**
     * The same scenario as RedTeamScreenVitalsTest's first test, on the real `emb-vitals` HandlerThread: 50 times over, a tap on
     * Activity A is interrupted by A's ScreenStop, the Vitals thread is left to finish (as it does while B's onCreate runs), then B
     * starts and stops. Counts where each interrupted moment was written.
     */
    @Test
    fun `F19 with a real Vitals thread, each interrupted moment is counted on the screen left or the next`() {
        val bus = EventBus(FakeErrorHandler())
        val scheduler = HandlerVitalsScheduler(FakeErrorHandler()).apply { start() }
        val vitalsThread = shadowOf(scheduler.handler.looper)
        // subscribed in the order VitalsDataSource.onDataCaptureEnabled subscribes them
        FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = bus).apply { subscribe() }
        val collector = VitalsCollector(bus).apply { subscribe() }
        ScreenVitalsWriter(bus, collector).apply { subscribe() }
        val interrupted = AtomicInteger()
        bus.addHandler(
            FocalMomentEnd.KEY,
            EventHandler {
                if (it.outcome == FocalOutcome.Interrupted) interrupted.incrementAndGet()
            },
        )

        var onScreenLeft = 0
        var onNextScreen = 0
        repeat(RUNS) { run ->
            val activityA = Any()
            val activityB = Any()
            bus.emit(ScreenStart.KEY, ScreenStart("A", ScreenSource.Activity, run, 0L, screenTag = activityA))
            vitalsThread.idle()
            bus.touch(MotionEvent.ACTION_DOWN)
            bus.touch(MotionEvent.ACTION_UP)
            vitalsThread.idle()

            val stopA = ScreenStop(ScreenSource.Activity, run, 0L, ScreenStop.Reason.Hidden, screenTag = activityA)
            bus.emit(ScreenStop.KEY, stopA)
            vitalsThread.idle() // B's onCreate and onStart run on the main thread meanwhile

            bus.emit(ScreenStart.KEY, ScreenStart("B", ScreenSource.Activity, run, 0L, screenTag = activityB))
            vitalsThread.idle()
            val stopB = ScreenStop(ScreenSource.Activity, run, 0L, ScreenStop.Reason.Hidden, screenTag = activityB)
            bus.emit(ScreenStop.KEY, stopB)
            vitalsThread.idle()

            onScreenLeft += stopA.interruptedMoments()
            onNextScreen += stopB.interruptedMoments()
        }
        scheduler.stop()

        assertEquals("each tap's moment was interrupted by the screen change", RUNS, interrupted.get())
        assertEquals(
            "every interrupted moment is counted on a screen (on the screen left: $onScreenLeft, on the next: $onNextScreen)",
            RUNS,
            onScreenLeft + onNextScreen,
        )
    }

    /**
     * A navigation destination change emits the old screen's stop and the new screen's start back to back on the main thread
     * (NavControllerTracker.onDestinationChanged), so whether the Vitals thread counts the interrupted moment before or after the
     * new screen's snapshot is a race. Nothing is idled between the stop and the start here.
     */
    @Test
    fun `F19 with a real Vitals thread, a moment interrupted by a destination change is counted on the next destination`() {
        val bus = EventBus(FakeErrorHandler())
        val scheduler = HandlerVitalsScheduler(FakeErrorHandler()).apply { start() }
        val vitalsThread = shadowOf(scheduler.handler.looper)
        FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = bus).apply { subscribe() }
        val collector = VitalsCollector(bus).apply { subscribe() }
        ScreenVitalsWriter(bus, collector).apply { subscribe() }
        val interrupted = AtomicInteger()
        bus.addHandler(
            FocalMomentEnd.KEY,
            EventHandler {
                if (it.outcome == FocalOutcome.Interrupted) interrupted.incrementAndGet()
            },
        )

        val controller = Any() // the navigation source tags every destination of an Activity with one object
        var onDestinationLeft = 0
        var onNextDestination = 0
        bus.emit(ScreenStart.KEY, ScreenStart("d0", ScreenSource.Navigation, 1, 0L, screenTag = controller))
        repeat(RUNS) { run ->
            vitalsThread.idle()
            bus.touch(MotionEvent.ACTION_DOWN)
            bus.touch(MotionEvent.ACTION_UP)
            vitalsThread.idle()

            val stop = ScreenStop(ScreenSource.Navigation, 1, 0L, ScreenStop.Reason.Navigated, screenTag = controller)
            bus.emit(ScreenStop.KEY, stop)
            bus.emit(ScreenStart.KEY, ScreenStart("d${run + 1}", ScreenSource.Navigation, 1, 0L, screenTag = controller))
            vitalsThread.idle()
            onDestinationLeft += stop.interruptedMoments()

            // stop the new destination straight away to read what it was given, then start it again for the next run
            val probe = ScreenStop(ScreenSource.Navigation, 1, 0L, ScreenStop.Reason.Navigated, screenTag = controller)
            bus.emit(ScreenStop.KEY, probe)
            onNextDestination += probe.interruptedMoments()
            bus.emit(ScreenStart.KEY, ScreenStart("d${run + 1}", ScreenSource.Navigation, 1, 0L, screenTag = controller))
        }
        scheduler.stop()

        assertEquals("each tap's moment was interrupted by the destination change", RUNS, interrupted.get())
        assertEquals(
            "every interrupted moment is counted on the next destination (on the one left: $onDestinationLeft, on the next: " +
                "$onNextDestination, on neither: ${RUNS - onDestinationLeft - onNextDestination})",
            RUNS,
            onNextDestination,
        )
    }

    private fun ScreenStop.interruptedMoments(): Int =
        writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS]?.toInt() ?: 0

    private fun EventBus.touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 0f, 0f, 0)
        try {
            emit(TOUCH_EVENTS, event)
        } finally {
            event.recycle()
        }
    }

    private companion object {
        const val RUNS = 50
    }
}
