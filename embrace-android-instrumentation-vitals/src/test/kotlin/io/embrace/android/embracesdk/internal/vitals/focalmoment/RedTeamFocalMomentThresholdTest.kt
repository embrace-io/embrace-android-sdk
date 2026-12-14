package io.embrace.android.embracesdk.internal.vitals.focalmoment

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.TOUCH_EVENTS
import io.embrace.android.embracesdk.internal.vitals.VitalsScheduler
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * Red-team cases F27 and F28 for C12: the remote thresholds `smoothness_idle_threshold_ms` and `smoothness_timeout_ms` reach
 * [FocalMomentTrackerImpl] unchecked (`ConfigResolver.resolveVitals`, `VitalsDataSource.onDataCaptureEnabled`). Belongs beside
 * `FocalMomentTrackerImplTest`.
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamFocalMomentThresholdTest {

    private val scheduler = CountingScheduler()
    private val eventBus = EventBus(FakeErrorHandler())
    private val ends = mutableListOf<FocalMomentEnd>().also { ends -> eventBus.addHandler(FocalMomentEnd.KEY) { ends.add(it) } }
    private val mainLooper = shadowOf(Looper.getMainLooper())

    /**
     * F28: with an idle threshold of 0 a quiet moment settles at once, but the main-thread check that should confirm it always reads
     * as "busy for at least the idle threshold" (0ms), so the moment is continued and settles again, for as long as it is open.
     */
    @Test
    fun `an idle threshold of zero settles a quiet moment after one main-thread check`() {
        FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = eventBus, idleThresholdMs = 0L).subscribe()
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_UP)

        repeat(20) {
            scheduler.delegate.runDue()
            mainLooper.idle()
        }
        assertTrue(
            "one main-thread check settles a quiet moment, but ${scheduler.mainChecks} were posted in 20 rounds",
            scheduler.mainChecks <= 1,
        )
    }

    /**
     * F27: with a timeout below zero the cut-off is before the moment opened, so the first frame ends it as timed out at a time
     * before its start.
     */
    @Test
    fun `a timeout below zero never ends a moment before it started`() {
        val tracker = FocalMomentTrackerImpl(scheduler = scheduler, clock = { 0L }, eventBus = eventBus, timeoutMs = -1_000L)
        tracker.subscribe()
        touch(MotionEvent.ACTION_DOWN)
        val nowNanos = SystemClock.uptimeMillis() * 1_000_000L
        tracker.onFrame(vsyncNanos = nowNanos, frameDispatchNanos = nowNanos, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 1)

        val end = ends.single()
        assertTrue(
            "ended ${(end.startUptimeNanos - end.endUptimeNanos) / 1_000_000L}ms before it started",
            end.endUptimeNanos >= end.startUptimeNanos,
        )
    }

    private fun touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, event)
        event.recycle()
    }

    /**
     * [FakeVitalsScheduler], counting the checks posted to the main thread.
     */
    private class CountingScheduler : VitalsScheduler {
        val delegate = FakeVitalsScheduler()
        var mainChecks = 0

        override fun post(action: Runnable) = delegate.post(action)
        override fun scheduleSettle(delayMs: Long, action: Runnable) = delegate.scheduleSettle(delayMs, action)
        override fun cancelSettle(action: Runnable) = delegate.cancelSettle(action)
        override fun postToMain(action: Runnable) {
            mainChecks++
            delegate.postToMain(action)
        }

        override fun newVitalsHandler(callback: Handler.Callback): Handler = delegate.newVitalsHandler(callback)
    }
}
