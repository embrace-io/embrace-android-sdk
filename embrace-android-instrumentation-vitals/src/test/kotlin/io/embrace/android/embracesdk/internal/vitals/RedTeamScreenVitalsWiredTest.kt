package io.embrace.android.embracesdk.internal.vitals

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * Red-team case V17 on the real focal moment tracker, running on a real `emb-vitals` thread, with the real collector and screen
 * vitals writer, subscribed in the order `VitalsDataSource.onDataCaptureEnabled` subscribes them (tracker, collector, writer).
 * Belongs beside `VitalsDataSourceTest`.
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamScreenVitalsWiredTest {

    private val errorHandler = FakeErrorHandler()
    private val eventBus = EventBus(errorHandler)
    private val scheduler = HandlerVitalsScheduler(errorHandler).apply { start() }
    private val tracker = FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = eventBus).apply { subscribe() }
    private val collector = VitalsCollector(eventBus).apply { subscribe() }
    private val writer = ScreenVitalsWriter(eventBus, collector).apply { subscribe() }

    @After
    fun tearDown() {
        writer.close()
        collector.close()
        tracker.close()
        scheduler.stop()
    }

    /**
     * Each round: an Activity screen starts, a tap opens a moment, and the Activity pauses, so its screen stops with the moment still
     * open. The stop is handled on the calling (main) thread, where the writer reads the totals; the tracker only posts the
     * interruption to the Vitals thread. The next Activity's screen starts once the Vitals thread has handled it, as on a device,
     * where the next Activity is created and started before it resumes. `ScreenVitalsWriter`: "a moment that a screen change ends
     * lands on the screen snapshotted next".
     */
    @Test
    fun `every moment an Activity stop interrupts is counted on the stopping screen or the next`() {
        var onStopping = 0L
        var onNext = 0L
        val before = collector.snapshotTotalsOnly()
        repeat(ROUNDS) {
            val stopping = Any()
            val next = Any()
            start(stopping)
            idleVitalsThread()
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_UP)
            idleVitalsThread()

            onStopping += stop(stopping)
            idleVitalsThread() // the next Activity is created and started meanwhile
            start(next)
            idleVitalsThread()
            onNext += stop(next)
            idleVitalsThread()
        }
        val interrupted = collector.totalsSince(before).interruptedMoments
        assertEquals("the collector counted every round's moment as interrupted", ROUNDS.toLong(), interrupted)
        assertEquals(
            "of $interrupted interrupted moments, $onStopping were counted on the stopping screen and $onNext on the next",
            ROUNDS.toLong(),
            onStopping + onNext,
        )
    }

    private fun start(tag: Any) =
        eventBus.emit(ScreenStart.KEY, ScreenStart("screen", ScreenSource.Activity, 1, timestampMs = 0L, screenTag = tag))

    /** Stops the screen, returning the interrupted moments written on its stop. */
    private fun stop(tag: Any): Long {
        val stop = ScreenStop(ScreenSource.Activity, 1, timestampMs = 0L, ScreenStop.Reason.Hidden, screenTag = tag)
        eventBus.emit(ScreenStop.KEY, stop)
        return stop.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS]?.toLong() ?: 0L
    }

    private fun touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, event)
        event.recycle()
    }

    private fun idleVitalsThread() = shadowOf(scheduler.handler.looper).idle()

    private companion object {
        const val ROUNDS = 200
    }
}
