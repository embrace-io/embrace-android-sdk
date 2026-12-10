package io.embrace.android.embracesdk.internal.vitals.focalmoment

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.MainThreadProbe
import io.embrace.android.embracesdk.internal.vitals.TOUCH_EVENTS
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(AndroidJUnit4::class)
internal class FocalMomentTrackerImplTest {
    private val scheduler = FakeVitalsScheduler()

    // Every focal moment start, end and block the trackers emit. Each tracker has its own bus, so a test's touches and screen
    // changes reach only the tracker it drives.
    private val starts = mutableListOf<FocalMomentStart>()
    private val ends = mutableListOf<FocalMomentEnd>()
    private val blocks = mutableListOf<MainThreadBlock>()
    private val eventBus = recordingBus()
    private val probingBus = recordingBus()

    // Without a probe, as when interaction responsiveness isn't captured.
    private val tracker = FocalMomentTrackerImpl(
        scheduler = scheduler,
        clock = { 0L },
        eventBus = eventBus,
    ).apply { subscribe() }

    private val mainLooper = shadowOf(Looper.getMainLooper())
    private val mainHandler = Handler(Looper.getMainLooper())

    // The probe's block callback, so a test can deliver a report at a chosen point in the moment.
    private lateinit var blockCallback: MainThreadProbe.BlockCallback

    // With a probe on the paused Robolectric main looper, as when interaction responsiveness is captured.
    private val probingTracker = FocalMomentTrackerImpl(
        scheduler = scheduler,
        clock = { 0L },
        eventBus = probingBus,
        probeFactory = { onBlock ->
            blockCallback = onBlock
            MainThreadProbe(
                looper = Looper.getMainLooper(),
                blockThresholdMs = 50L,
                onBlock = onBlock,
                errorHandler = FakeErrorHandler(),
            )
        },
    ).apply { subscribe() }

    // The tracker reads time from SystemClock.uptimeMillis; Robolectric keeps it paused until advance()
    // moves it, so all vsync times are expressed relative to [start], captured before the clock moves.
    private val start = SystemClock.uptimeMillis() * 1_000_000L

    @Test
    fun `after release the aftermath settles at the tighter threshold and ends at the next signal`() {
        tracker.touchDown(nowMs())
        assertTrue(scheduler.scheduled)

        redraw(vsyncNanos = start + 16.ms)
        tracker.touchEnd() // finger up -> 100ms threshold

        // 34ms since last activity: under the tight threshold, not settled
        settleAfter(50)
        assertTrue("not settled yet", ends.isEmpty())
        assertTrue(scheduler.scheduled)

        // 134ms since last activity: past the tight threshold (a held finger would still wait on 500ms)
        settleAfter(100)
        assertTrue("settled, not yet ended", ends.isEmpty())
        assertFalse(scheduler.scheduled)

        // a screen stop ends it, dated from start to last activity (16ms in)
        tracker.screenStop()
        val end = ends.single()
        assertEquals(FocalOutcome.Settled, end.outcome)
        assertEquals(16L, end.durationMs)
    }

    @Test
    fun `a held finger uses the longer grace, not the tight threshold`() {
        tracker.touchDown(nowMs())
        redraw(vsyncNanos = start + 16.ms)

        // 134ms since activity: past the tight threshold but the finger is still down, so not settled
        settleAfter(150)
        assertTrue("held finger uses the longer grace", scheduler.scheduled)
        assertTrue(ends.isEmpty())

        // 534ms since activity: past the held grace
        settleAfter(400)
        assertFalse(scheduler.scheduled)

        tracker.screenStop()
        assertEquals(FocalOutcome.Settled, ends.single().outcome)
        assertEquals(16L, ends.single().durationMs)
    }

    @Test
    fun `a touch move refreshes liveness and keeps a quiet focal moment open while the finger is down`() {
        tracker.touchDown(nowMs())

        // a move 400ms in (no redraws) keeps the finger "live"
        advance(400)
        tracker.touchMove()

        // without the move this would have settled by 500ms; the move pushed the baseline out
        settleAfter(100) // now 500ms; 100ms since the move
        assertTrue("not settled: the move refreshed liveness", scheduler.scheduled)
        assertTrue(ends.isEmpty())

        // settles 500ms after the move
        settleAfter(400) // now 900ms; 500ms since the move
        assertFalse(scheduler.scheduled)
    }

    @Test
    fun `a move after a settle ends the settled moment and opens a fresh one`() {
        tracker.touchDown(nowMs())
        redraw(vsyncNanos = start + 16.ms)

        // no further activity: the held grace elapses and the focal moment settles
        settleAfter(600)
        assertFalse(scheduler.scheduled)
        assertTrue("settled, not yet ended", ends.isEmpty())

        // the finger never lifted; resuming the drag ends the settled moment and opens a new one
        tracker.touchMove()
        assertEquals(FocalOutcome.Settled, ends.single().outcome)
        assertEquals(16L, ends.single().durationMs)
        assertEquals("a fresh interaction opened", 2, starts.size)
        assertTrue(scheduler.scheduled)
    }

    @Test
    fun `once the finger lifts, the tight threshold applies`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()

        // 99ms: one ms short of the tight threshold (a held finger would wait 500ms)
        settleAfter(99)
        assertTrue(scheduler.scheduled)

        // 100ms: at the tight threshold -> settled
        settleAfter(1)
        assertFalse(scheduler.scheduled)
    }

    @Test
    fun `a new screen interrupts the interaction immediately without opening a new focal moment`() {
        tracker.touchDown(nowMs())
        redraw(vsyncNanos = start + 16.ms)
        advance(40)
        eventBus.emit(ScreenStart.KEY, ScreenStart("next", ScreenSource.Activity, screenId = 2, timestampMs = 0L, screenTag = null))

        val end = ends.single()
        assertEquals(FocalOutcome.Interrupted, end.outcome)
        assertEquals("ends at the last frame, not the interrupt", 16L, end.durationMs)
        assertEquals("startup opens nothing", 1, starts.size)
        assertFalse(scheduler.scheduled)
    }

    @Test
    fun `a navigation screen change interrupts an open moment, and ends a settled one as settled`() {
        tracker.touchDown(nowMs())
        redraw(vsyncNanos = start + 16.ms)
        eventBus.emit(
            ScreenStop.KEY,
            ScreenStop(ScreenSource.Navigation, screenId = 1, timestampMs = 0L, ScreenStop.Reason.Navigated, screenTag = null),
        )
        assertEquals(FocalOutcome.Interrupted, ends.single().outcome)

        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)
        settleAfter(150) // settled
        eventBus.emit(ScreenStart.KEY, ScreenStart("detail", ScreenSource.Navigation, screenId = 1, timestampMs = 0L, screenTag = null))
        assertEquals(FocalOutcome.Settled, ends.last().outcome)
        assertEquals(2, ends.size)
    }

    @Test
    fun `pause interrupts an open interaction immediately`() {
        tracker.touchDown(nowMs())
        redraw(vsyncNanos = start + 16.ms)
        advance(30)
        tracker.screenStop()

        val end = ends.single()
        assertEquals(FocalOutcome.Interrupted, end.outcome)
        assertEquals("ends at the last frame, not the interrupt", 16L, end.durationMs)
        assertFalse(scheduler.scheduled)
    }

    @Test
    fun `a slow frame delivered after the settle resumes the moment, which then ends at that frame`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd() // finger up -> tight threshold
        redraw(vsyncNanos = start + 16.ms) // last known frame

        // The main thread was blocked building a slow frame; the settle timeout elapses before that
        // frame's metrics are delivered.
        settleAfter(200)
        assertFalse("settled, not ended", scheduler.scheduled)
        assertTrue(ends.isEmpty())

        // the slow frame's metrics finally arrive (contiguous vsync) and continue the settled moment
        redraw(vsyncNanos = start + 20.ms)
        assertTrue("resumed", scheduler.scheduled)

        // it settles again, and the next signal ends the moment at the late frame
        settleAfter(0)
        tracker.screenStop()

        val end = ends.single()
        assertEquals(FocalOutcome.Settled, end.outcome)
        assertEquals(20L, end.durationMs)
    }

    @Test
    fun `each focal moment emits one start and one end, a touch-down's window starting at its event and a move's when it opened`() {
        val downMs = nowMs()
        tracker.touchDown(eventTime = downMs - 20) // occurred 20ms before it was processed
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)
        settleAfter(150) // settled
        val opened = FocalMomentStart(
            openedUptimeNanos = start,
            openedEpochMs = 0L,
            inputEventUptimeMs = downMs - 20,
            inputProcessedUptimeMs = downMs,
        )
        assertEquals("the start keeps when the moment opened", listOf(opened), starts)
        assertTrue("a settled moment hasn't ended yet", ends.isEmpty())

        tracker.screenStop() // ends it, settled at the frame
        val end = ends.single()
        assertEquals(FocalMomentType.Interaction, end.type)
        assertEquals(FocalOutcome.Settled, end.outcome)
        assertEquals("the window starts at the touch-down's event", start - 20.ms, end.startUptimeNanos)
        assertEquals("its epoch 20ms back from the clock's 0", -20L, end.startEpochMs)
        assertEquals("settled at the frame", start + 16.ms, end.endUptimeNanos)
        assertFalse(end.reported)

        tracker.touchMove() // a move opens the next moment
        redraw(vsyncNanos = start + 170.ms)
        tracker.screenStop() // and a screen change interrupts it at its last activity
        assertFalse("a move carries no input timing", starts.last().hasInput)
        assertEquals(FocalMomentStart.NO_INPUT, starts.last().inputEventUptimeMs)
        assertEquals("nor is it back-dated to the earlier touch-down", starts.last().openedUptimeNanos, ends.last().startUptimeNanos)
        assertEquals(FocalOutcome.Interrupted, ends.last().outcome)
        assertEquals(start + 170.ms, ends.last().endUptimeNanos)
        assertEquals(2, starts.size)
        assertEquals(2, ends.size)
    }

    @Test
    fun `a moment ends reported only when marked while open, and the mark never carries into another moment`() {
        tracker.markForReport() // no moment open: marks nothing
        tracker.touchDown(nowMs())
        tracker.screenStop()
        assertFalse("unmarked", ends.last().reported)

        tracker.touchDown(nowMs())
        tracker.markForReport()
        tracker.markForReport() // the same as marking once
        tracker.screenStop()
        assertTrue("marked while open", ends.last().reported)

        tracker.touchDown(nowMs())
        tracker.screenStop()
        assertFalse("the previous moment's mark doesn't carry", ends.last().reported)

        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)
        settleAfter(150)
        tracker.markForReport() // settled, but not yet ended
        tracker.screenStop()
        assertEquals(FocalOutcome.Settled, ends.last().outcome)
        assertTrue("marked while settled", ends.last().reported)
        assertEquals(4, ends.size)
    }

    @Test
    fun `backdateTo moves only an open moment's start earlier, with its start epoch`() {
        tracker.backdateTo(start - 500.ms) // no moment open: does nothing
        tracker.touchDown(nowMs())
        tracker.backdateTo(start - 100.ms)
        tracker.backdateTo(start - 50.ms) // later than the start: ignored
        tracker.screenStop()

        val end = ends.single()
        assertEquals(start - 100.ms, end.startUptimeNanos)
        assertEquals("the epoch moves with it, from the clock's 0", -100L, end.startEpochMs)
        assertEquals("the moment opened when it opened", start, starts.single().openedUptimeNanos)
    }

    @Test
    fun `an in-flight frame back-dates the start to its render dispatch, even before the touch-down, but ends at its visible vsync`() {
        tracker.touchDown(nowMs() - 10) // focal moment opens here, at start, for a touch-down that occurred 10ms earlier
        tracker.touchEnd() // finger up -> tight threshold

        // A frame already being rendered when the user touched: its render was dispatched 30ms before the
        // moment opened (20ms before the touch-down) and it became visible 10ms after. It's part of the moment in full, so the
        // moment must cover the whole render — back-dated past the touch-down to the dispatch — while ending at the visible vsync.
        redraw(
            vsyncNanos = start + 10.ms, // becomes visible 10ms in
            frameDispatchNanos = start - 30.ms, // render dispatched 30ms before the touch
        )

        settleAfter(200)
        assertFalse("settled", scheduler.scheduled)

        tracker.screenStop()
        assertEquals("the start event keeps when the moment opened", start, starts.single().openedUptimeNanos)
        val end = ends.single()
        assertEquals(FocalOutcome.Settled, end.outcome)
        assertEquals("the window starts at the render dispatch", start - 30.ms, end.startUptimeNanos)
        assertEquals("and ends at the frame's visible vsync", start + 10.ms, end.endUptimeNanos)
        // the start epoch shifts back by the same 30ms (clock is fixed at 0), so the end (10ms) stays put
        assertEquals(-30L, end.startEpochMs)
    }

    @Test
    fun `a frame after a real idle gap ends the settled moment at its settle and opens nothing`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)
        settleAfter(120) // past the tight threshold -> settled
        assertTrue(ends.isEmpty())
        assertFalse(scheduler.scheduled)

        // a redraw long after the gap (e.g. an async repaint with no trigger) ends the settled moment
        redraw(vsyncNanos = start + 5000.ms)

        val end = ends.single()
        assertEquals(FocalOutcome.Settled, end.outcome)
        assertEquals(16L, end.durationMs)
        assertEquals("the orphan frame opens no moment", 1, starts.size)
        assertFalse(scheduler.scheduled)
    }

    @Test
    fun `frames delivered outside a focal moment open nothing`() {
        redraw(vsyncNanos = start)

        assertTrue(starts.isEmpty())
        assertFalse(scheduler.scheduled)
    }

    @Test
    fun `a touch-down while a moment is open continues it rather than opening another`() {
        tracker.touchDown(nowMs())
        advance(50)
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        settleAfter(100)
        tracker.screenStop()

        assertEquals(1, starts.size)
        assertEquals("settles 100ms after the second touch-down", 50L, ends.single().durationMs)
    }

    @Test
    fun `continuous frames past the latest input end the moment as timed out at the cut-off, reported if marked`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        tracker.markForReport()
        redraw(vsyncNanos = start + 4_999.ms)
        assertTrue("before the cut-off", ends.isEmpty())

        redraw(vsyncNanos = start + 5_001.ms)
        val end = ends.single()
        assertEquals(FocalOutcome.Timeout, end.outcome)
        assertEquals("at the latest input plus the timeout", start + 5_000.ms, end.endUptimeNanos)
        assertTrue(end.reported)

        redraw(vsyncNanos = start + 5_017.ms)
        assertEquals("later frames open nothing", 1, starts.size)
        assertEquals(1, ends.size)
    }

    @Test
    fun `gestures that keep coming for longer than the timeout never time out`() {
        repeat(10) {
            tracker.touchDown(nowMs())
            tracker.touchMove()
            tracker.touchEnd()
            redraw(vsyncNanos = nowMs() * 1_000_000L)
            advance(1_000)
        }

        assertTrue(ends.isEmpty())
        assertEquals(1, starts.size)
    }

    @Test
    fun `a moment that settled before the cut-off ends settled, even at a contiguous frame past it`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 4_950.ms)
        settleAfter(5_100) // settled at its last frame, before the cut-off

        redraw(vsyncNanos = start + 5_010.ms) // within the idle threshold of the settle, but past the cut-off
        val end = ends.single()
        assertEquals(FocalOutcome.Settled, end.outcome)
        assertEquals(start + 4_950.ms, end.endUptimeNanos)
    }

    @Test
    fun `a main thread busy past the cut-off ends the moment as timed out`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)
        blockMainThread(150)
        scheduler.runPending() // settling: the check is posted 150ms in

        blockMainThread(5_000)
        mainLooper.idle() // the check runs 5150ms in, past the cut-off

        val end = ends.single()
        assertEquals(FocalOutcome.Timeout, end.outcome)
        assertEquals(start + 5_000.ms, end.endUptimeNanos)
        assertFalse("nothing is left scheduled", scheduler.scheduled)
    }

    @Test
    fun `a busy main thread keeps a quiet moment open, without a probe`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)

        // the settle comes due 150ms into a 400ms main-thread block
        blockMainThread(150)
        scheduler.runPending()
        assertFalse("settling: waiting on the main thread", scheduler.scheduled)

        blockMainThread(250)
        mainLooper.idle() // the block ends and the main-thread check runs, 250ms late
        assertTrue("the busy main thread continues the moment", scheduler.scheduled)

        settleAfter(99)
        assertTrue("99ms after the block: not settled", scheduler.scheduled)
        settleAfter(1)
        assertFalse("100ms after the block: settled", scheduler.scheduled)

        tracker.screenStop()
        assertEquals(FocalOutcome.Settled, ends.single().outcome)
        assertEquals("ends when the main thread caught up", 400L, ends.single().durationMs)
        assertTrue("no probe, no blocks", blocks.isEmpty())
    }

    @Test
    fun `a main thread busy for less than the idle threshold doesn't continue the moment`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)

        advance(150)
        scheduler.runPending() // settling
        blockMainThread(60) // the check waits behind 60ms of main-thread work
        mainLooper.idle()
        assertFalse("settled", scheduler.scheduled)

        tracker.screenStop()
        assertEquals(FocalOutcome.Settled, ends.single().outcome)
        assertEquals("ends at the last frame", 16L, ends.single().durationMs)
    }

    @Test
    fun `activity while the main-thread check is in flight continues the moment`() {
        tracker.touchDown(nowMs())
        tracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms)

        advance(150)
        scheduler.runPending() // settling: the check is on its way to the main thread
        redraw(vsyncNanos = start + 160.ms) // but a frame arrives first
        assertTrue("the frame continues the moment", scheduler.scheduled)

        mainLooper.idle() // the check comes back to an open moment, and changes nothing
        assertTrue(scheduler.scheduled)
        assertTrue(ends.isEmpty())

        settleAfter(120)
        tracker.screenStop()
        assertEquals("ends at the frame", 160L, ends.single().durationMs)
    }

    @Test
    fun `a main-thread block during a moment is emitted, and the end stops the probe`() {
        probingTracker.touchDown(nowMs())
        mainHandler.post { blockMainThread(200) } // a 200ms block queued ahead of the probe
        advance(250)
        probingTracker.screenStop()

        assertEquals("late by the block less the probe's pace", listOf(MainThreadBlock(184L)), blocks)
        assertEquals("the end stops the probe", Duration.ZERO, mainLooper.nextScheduledTaskTime)
    }

    @Test
    fun `a block in progress at the settle is emitted, and the moment ends after it`() {
        probingTracker.touchDown(nowMs())
        probingTracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms, target = probingTracker)

        // the settle comes due 150ms into a 400ms main-thread block
        blockMainThread(150)
        scheduler.runPending()
        blockMainThread(250)
        mainLooper.idle() // the block ends: the probe reports it, then the main-thread check runs late

        settleAfter(100)
        probingTracker.screenStop()
        assertEquals("the whole block: the first probe is due at the moment start", listOf(MainThreadBlock(400L)), blocks)
        assertEquals("ends at the block's end", 400L, ends.single().durationMs)
    }

    @Test
    fun `the probe stops while the moment is settled and restarts when a late frame continues it`() {
        probingTracker.touchDown(nowMs())
        probingTracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms, target = probingTracker)
        assertNotEquals("an open moment probes", Duration.ZERO, mainLooper.nextScheduledTaskTime)

        settleAfter(120)
        assertEquals("settling stops the probe", Duration.ZERO, mainLooper.nextScheduledTaskTime)

        // contiguous with the settle: the moment continues
        redraw(vsyncNanos = start + 20.ms, target = probingTracker)
        assertEquals("continuing restarts the probe from now", Duration.ofMillis(nowMs()), mainLooper.nextScheduledTaskTime)
    }

    @Test
    fun `a block reported once the moment has settled or ended is not emitted`() {
        probingTracker.touchDown(nowMs())
        probingTracker.touchEnd()
        redraw(vsyncNanos = start + 16.ms, target = probingTracker)
        settleAfter(120) // settled at the frame

        blockCallback.onBlock(nowMs(), 80L) // a report already on its way when the moment settled
        assertFalse("a block doesn't continue a settled moment", scheduler.scheduled)
        probingTracker.screenStop()
        blockCallback.onBlock(nowMs(), 80L) // and one after it ended

        assertTrue(blocks.isEmpty())
        assertEquals(16L, ends.single().durationMs)
    }

    @Test
    fun `close stops the probe of an open moment`() {
        probingTracker.touchDown(nowMs())
        assertNotEquals(Duration.ZERO, mainLooper.nextScheduledTaskTime)

        probingTracker.close()
        assertEquals(Duration.ZERO, mainLooper.nextScheduledTaskTime)
    }

    private fun recordingBus() = EventBus(FakeErrorHandler()).apply {
        addHandler(FocalMomentStart.KEY, EventHandler { starts += it })
        addHandler(FocalMomentEnd.KEY, EventHandler { ends += it })
        addHandler(MainThreadBlock.KEY, EventHandler { blocks += it })
    }

    private fun FocalMomentTrackerImpl.bus() = if (this === tracker) eventBus else probingBus

    /** A touch-down that occurred at [eventTime], dispatched now. */
    private fun FocalMomentTrackerImpl.touchDown(eventTime: Long) = touch(MotionEvent.ACTION_DOWN, eventTime)

    private fun FocalMomentTrackerImpl.touchMove() = touch(MotionEvent.ACTION_MOVE, nowMs())

    private fun FocalMomentTrackerImpl.touchEnd() = touch(MotionEvent.ACTION_UP, nowMs())

    /** Dispatches a touch event of [action] that occurred at [eventTime], as the window callback emits it. */
    private fun FocalMomentTrackerImpl.touch(action: Int, eventTime: Long) {
        val event = MotionEvent.obtain(eventTime, eventTime, action, 0f, 0f, 0)
        try {
            bus().emit(TOUCH_EVENTS, event)
        } finally {
            event.recycle()
        }
    }

    /** The current screen stops, as a screen source reports it. */
    private fun FocalMomentTrackerImpl.screenStop() =
        bus().emit(
            ScreenStop.KEY,
            ScreenStop(ScreenSource.Activity, screenId = 1, timestampMs = 0L, ScreenStop.Reason.Hidden, screenTag = null),
        )

    private fun nowMs() = SystemClock.uptimeMillis()

    /** Advances the clock by [millis] with a responsive main thread, so a running probe stays on time. */
    private fun advance(millis: Long) = mainLooper.idleFor(Duration.ofMillis(millis))

    /** Advances the clock by [millis] without running the main looper, as a blocked main thread would. */
    private fun blockMainThread(millis: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(millis))

    /**
     * Advances the clock by [millis], runs the pending settle check, and then lets a responsive main thread answer any main-thread
     * check it posted.
     */
    private fun settleAfter(millis: Long) {
        advance(millis)
        scheduler.runPending()
        mainLooper.idle()
    }

    /**
     * A frame delivered to [target] on the Vitals thread; processed synchronously. [frameDispatchNanos] defaults to
     * the vsync (an instantaneous frame); pass an earlier value to model a frame whose render took time.
     */
    private fun redraw(
        vsyncNanos: Long,
        frameDispatchNanos: Long = vsyncNanos,
        target: FocalMomentTrackerImpl = tracker,
    ) =
        target.onFrame(vsyncNanos, frameDispatchNanos, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 1)

    /** The length of the moment's final window. */
    private val FocalMomentEnd.durationMs: Long get() = (endUptimeNanos - startUptimeNanos) / 1_000_000L

    /** Milliseconds expressed in the nanosecond base the tracker works in. */
    private val Int.ms: Long get() = this * 1_000_000L
}
