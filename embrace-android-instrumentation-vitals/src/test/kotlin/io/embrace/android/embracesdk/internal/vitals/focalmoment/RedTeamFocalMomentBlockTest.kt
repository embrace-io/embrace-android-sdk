package io.embrace.android.embracesdk.internal.vitals.focalmoment

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.MainThreadProbe
import io.embrace.android.embracesdk.internal.vitals.TOUCH_EVENTS
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Red-team reproduction of F20: a main-thread freeze past the moment's timeout that starts just before the settle check is posted.
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamFocalMomentBlockTest {
    private val scheduler = FakeVitalsScheduler()
    private val ends = mutableListOf<FocalMomentEnd>()
    private val blocks = mutableListOf<MainThreadBlock>()
    private val bus = EventBus(FakeErrorHandler()).apply {
        addHandler(FocalMomentEnd.KEY, EventHandler { ends += it })
        addHandler(MainThreadBlock.KEY, EventHandler { blocks += it })
    }
    private val tracker = FocalMomentTrackerImpl(
        scheduler = scheduler,
        clock = { 0L },
        eventBus = bus,
        probeFactory = { onBlock ->
            MainThreadProbe(
                looper = Looper.getMainLooper(),
                blockThresholdMs = 50L,
                onBlock = onBlock,
                errorHandler = FakeErrorHandler(),
            )
        },
    ).apply { subscribe() }
    private val mainLooper = shadowOf(Looper.getMainLooper())

    /**
     * The probe's next message is due 112ms in, and the settle check is posted at 100ms, so the check is queued ahead of the probe's
     * message. The main thread then freezes for 5.1s: the check runs first and ends the moment as timed out, and the probe's report of
     * the freeze arrives with no moment open.
     */
    @Test
    fun `F20 a freeze past the timeout that starts just before the idle threshold is reported as a block`() {
        openMomentAndReleaseTouch()
        mainLooper.idleFor(Duration.ofMillis(100))
        scheduler.runPending() // the settle comes due: the main-thread check is posted now
        ShadowSystemClock.advanceBy(Duration.ofMillis(5_100))
        mainLooper.idle()

        assertEquals("the moment timed out", FocalOutcome.Timeout, ends.single().outcome)
        assertTrue("the 5s freeze is reported as a block, blocks=$blocks", blocks.any { it.durationMs >= 5_000L })
    }

    /**
     * Same freeze, but it starts after the probe's message was due, so the probe's message is queued ahead of the check.
     */
    @Test
    fun `control F20 a freeze that starts after the probe was due is reported as a block`() {
        openMomentAndReleaseTouch()
        mainLooper.idleFor(Duration.ofMillis(100))
        ShadowSystemClock.advanceBy(Duration.ofMillis(15)) // the main thread is already stuck when the probe's message falls due
        scheduler.runPending()
        ShadowSystemClock.advanceBy(Duration.ofMillis(5_085))
        mainLooper.idle()

        assertEquals(FocalOutcome.Timeout, ends.single().outcome)
        assertTrue("blocks=$blocks", blocks.any { it.durationMs >= 5_000L })
    }

    private fun openMomentAndReleaseTouch() {
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_UP)
    }

    private fun touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 0f, 0f, 0)
        try {
            bus.emit(TOUCH_EVENTS, event)
        } finally {
            event.recycle()
        }
    }
}
