package io.embrace.android.embracesdk.internal.vitals

import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessCapture
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/**
 * Red-team reproductions. Each test states what the documentation promises and is expected to FAIL at 618d0b782.
 *
 * Belongs at: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/
 * Run with:   copy into the module, then ./gradlew verify --continue (the only Gradle run the repository's AGENTS.md allows)
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamScreenVitalsTest {

    /**
     * ScreenVitalsWriter's class doc: "a moment that a screen change ends lands on the screen snapshotted next".
     *
     * The tracker's ScreenStop handler only posts a message to the Vitals thread, while the writer reads the stopping screen's totals
     * inside the same emit. Between Activity A's stop (POST_PAUSED) and Activity B's start (PRE_RESUMED) the main thread runs B's
     * onCreate and onStart, so the Vitals thread has counted the moment's end before B is snapshotted. The scheduler below makes
     * that hop explicit: nothing sent to the Vitals thread is handled until the test runs it.
     */
    @Test
    fun `F19 the focal moment a screen change ends is counted on one of the two Activity screens`() {
        val bus = EventBus(FakeErrorHandler())
        val scheduler = QueueingVitalsScheduler()
        // subscribed in the order VitalsDataSource.onDataCaptureEnabled subscribes them
        FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = bus).apply { subscribe() }
        val collector = VitalsCollector(bus).apply { subscribe() }
        ScreenVitalsWriter(bus, collector).apply { subscribe() }
        val ends = mutableListOf<FocalMomentEnd>()
        bus.addHandler(FocalMomentEnd.KEY, EventHandler { ends += it })

        val activityA = Any()
        val activityB = Any()

        // Activity A resumes, and the user taps something on it that starts Activity B
        bus.emit(ScreenStart.KEY, ScreenStart("A", ScreenSource.Activity, 1, 0L, screenTag = activityA))
        bus.touch(MotionEvent.ACTION_DOWN)
        bus.touch(MotionEvent.ACTION_UP)
        scheduler.runVitalsThread() // the moment opens on the Vitals thread

        // A pauses: its ScreenStop is emitted on the main thread, and the writer reads A's totals inside that emit
        val stopA = ScreenStop(ScreenSource.Activity, 1, 0L, ScreenStop.Reason.Hidden, screenTag = activityA)
        bus.emit(ScreenStop.KEY, stopA)

        // the Vitals thread handles the screen change while B's onCreate and onStart run on the main thread
        scheduler.runVitalsThread()
        assertEquals("the screen change ended the moment", 1, ends.size)

        // B resumes, and later pauses
        bus.emit(ScreenStart.KEY, ScreenStart("B", ScreenSource.Activity, 2, 0L, screenTag = activityB))
        scheduler.runVitalsThread()
        val stopB = ScreenStop(ScreenSource.Activity, 2, 0L, ScreenStop.Reason.Hidden, screenTag = activityB)
        bus.emit(ScreenStop.KEY, stopB)

        val counted = listOf(stopA, stopB).sumOf {
            it.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS]?.toInt() ?: 0
        }
        assertEquals("the interrupted moment is counted on the screen it happened on, or the next", 1, counted)
    }

    /**
     * FocalMomentStart's doc: "Focal moments never overlap". SmoothnessCapture back-dates the open moment to the start of the
     * collector's current janky frame group, which can lie inside the moment that ended before it.
     */
    @Test
    fun `F23 a moment back-dated to a janky frame group does not overlap the moment before it`() {
        val bus = EventBus(FakeErrorHandler())
        val scheduler = FakeVitalsScheduler()
        val mainLooper = shadowOf(Looper.getMainLooper())
        val tracker = FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = bus).apply { subscribe() }
        val collector = VitalsCollector(bus).apply { subscribe() }
        val smoothness = SmoothnessCapture(
            eventBus = bus,
            emit = {},
            collector = collector,
            reportDroppedFramesPerSecond = 10,
            tracker = tracker,
        ).apply { subscribe() }
        val ends = mutableListOf<FocalMomentEnd>()
        bus.addHandler(FocalMomentEnd.KEY, EventHandler { ends += it })
        // the order VitalsDataSource hands frames to them
        val listeners = arrayOf<FrameListener>(tracker, collector, smoothness)

        val first = SystemClock.uptimeMillis() * NANOS_PER_MS

        // first interaction: one janky frame (6 reference frames dropped, under the report threshold), then it settles
        bus.touch(MotionEvent.ACTION_DOWN)
        bus.touch(MotionEvent.ACTION_UP)
        listeners.frame(vsyncNanos = first + 20 * NANOS_PER_MS, frameDispatchNanos = first + 4 * NANOS_PER_MS)
        mainLooper.idleFor(Duration.ofMillis(150))
        scheduler.runPending()
        mainLooper.idle()

        // second interaction 350ms after the first: its janky frame falls within a second of the first moment's janky frame
        mainLooper.idleFor(Duration.ofMillis(200))
        val second = SystemClock.uptimeMillis() * NANOS_PER_MS
        bus.touch(MotionEvent.ACTION_DOWN)
        listeners.frame(vsyncNanos = second + 10 * NANOS_PER_MS, frameDispatchNanos = second + 2 * NANOS_PER_MS)
        bus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 0L, ScreenStop.Reason.Hidden, screenTag = null))

        assertEquals("both moments ended", 2, ends.size)
        assertTrue(
            "the second moment's window starts no earlier than the first one's ended, but it starts " +
                "${(ends[0].endUptimeNanos - ends[1].startUptimeNanos) / NANOS_PER_MS}ms before",
            ends[1].startUptimeNanos >= ends[0].endUptimeNanos,
        )
    }

    private fun EventBus.touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 0f, 0f, 0)
        try {
            emit(TOUCH_EVENTS, event)
        } finally {
            event.recycle()
        }
    }

    /** A frame that overran its budget by 100ms, handed to each listener in order, as VitalsFrameMetricsListener does. */
    private fun Array<FrameListener>.frame(vsyncNanos: Long, frameDispatchNanos: Long) = forEach {
        it.onFrame(vsyncNanos, frameDispatchNanos, jankNanos = 100 * NANOS_PER_MS, stuckNanos = 100 * NANOS_PER_MS, expectedFrames = 7)
    }

    /**
     * Holds every message sent to the Vitals thread until the test runs it, as a hop to another thread is never handled inside the
     * emit that sent it.
     */
    private class QueueingVitalsScheduler : VitalsScheduler {
        private val queued = ArrayList<Message>()
        private var handler: Handler? = null

        override fun post(action: Runnable) = action.run()
        override fun scheduleSettle(delayMs: Long, action: Runnable) {}
        override fun cancelSettle(action: Runnable) {}
        override fun postToMain(action: Runnable) {}

        override fun newVitalsHandler(callback: Handler.Callback): Handler =
            object : Handler(Looper.getMainLooper(), callback) {
                override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                    queued += Message.obtain(msg)
                    return true
                }
            }.also { handler = it }

        fun runVitalsThread() {
            val messages = queued.toList()
            queued.clear()
            messages.forEach { checkNotNull(handler).dispatchMessage(it) }
        }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
