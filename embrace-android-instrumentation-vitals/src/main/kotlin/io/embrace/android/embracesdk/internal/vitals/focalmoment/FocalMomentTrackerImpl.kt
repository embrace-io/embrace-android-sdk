package io.embrace.android.embracesdk.internal.vitals.focalmoment

import android.os.Handler
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.MainThreadProbe
import io.embrace.android.embracesdk.internal.vitals.SettleTracker
import io.embrace.android.embracesdk.internal.vitals.TOUCH_EVENTS
import io.embrace.android.embracesdk.internal.vitals.VitalsScheduler

/**
 * Tracks focal moments: the windows while the user is actively engaged. A focal moment opens on a touch-down (or a touch move),
 * stays open while there is activity (a redraw, a touch, or a busy main thread), and ends once it has been quiet for the idle
 * threshold, when a screen change interrupts it, or once it has run [timeoutMs] past its latest input. Its start and end are
 * emitted as [FocalMomentStart] / [FocalMomentEnd] events, which the vitals captures observe to capture their own data over each
 * moment.
 *
 * Focal moments are time-adjusted to cover any poor user experiences. A moment opened by a touch-down starts at the touch-down's OS
 * event time, so it covers the touch's dispatch delay. It's also back-dated if there was a frame busy rendering when the focal
 * moment opened, and a capture can back-date it further with [backdateTo] to cover what it counts. While a quiet
 * moment only settles once a round trip through the main thread shows that the main thread isn't busy, so a moment never ends
 * while the main thread is blocked.
 *
 * When interaction responsiveness is captured, a [MainThreadProbe] also runs while a moment
 * is open, and each block it reports is emitted as a [MainThreadBlock] event; blocks don't affect the moment itself.
 *
 * The whole state machine runs on the Vitals handler thread: [onFrame] is delivered there, the settle timeout elapses there, and
 * the main-thread touch, screen and block events hop onto it as messages to its Vitals handler, which [handleMessage] dispatches by
 * their `what`, so the state needs no synchronization.
 */
internal class FocalMomentTrackerImpl(
    private val scheduler: VitalsScheduler,
    private val clock: Clock,
    // Touch and screen events are handled from it once subscribed; focal moment start, end and block events are emitted on it, on
    // the Vitals thread.
    private val eventBus: EventBus,
    // How long a moment must be quiet before it settles, and how long while a touch is held down (press and hold).
    private val idleThresholdMs: Long = FocalMomentTracker.DEFAULT_IDLE_THRESHOLD_MS,
    private val heldIdleThresholdMs: Long = FocalMomentTracker.DEFAULT_HELD_IDLE_THRESHOLD_MS,
    // How long a moment may run past its latest input: continuous redraw or a busy main thread can otherwise keep it open forever.
    private val timeoutMs: Long = FocalMomentTracker.DEFAULT_TIMEOUT_MS,
    // Only non-null when interaction responsiveness is captured; builds the probe whose blocks are emitted as MainThreadBlock events.
    probeFactory: ((MainThreadProbe.BlockCallback) -> MainThreadProbe)? = null,
) : FocalMomentTracker, FrameListener, Handler.Callback, AutoCloseable {

    // Every hop onto the Vitals thread is a message to this handler, dispatched to handleMessage by its `what`, so a hop allocates
    // nothing beyond a pooled Message. Nothing is sent until the tracker is subscribed, so handing it `this` here is safe.
    private val handler: Handler = scheduler.newVitalsHandler(this)

    // The check posted to the main thread, answered on the Vitals thread with MSG_MAIN_THREAD_CHECKED. A Runnable, as it runs on the
    // main thread rather than on the Vitals handler.
    private val mainThreadCheckRunnable = Runnable { runMainThreadCheck() }

    // Every handler is called on the emitting (main) thread, so each only hops onto the Vitals thread. The touch handler runs while
    // the event is dispatched, so it reads what it needs from it straight away.
    private val touchHandler = EventHandler<MotionEvent> { event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pendingDownEventMs = event.eventTime
                pendingDownProcessedMs = SystemClock.uptimeMillis()
                handler.sendEmptyMessage(MSG_TOUCH_DOWN)
            }

            MotionEvent.ACTION_MOVE -> handler.sendEmptyMessage(MSG_TOUCH_MOVE)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> handler.sendEmptyMessage(MSG_TOUCH_END)
        }
    }

    // A screen from any source starting or stopping interrupts the open focal moment.
    private val screenStartHandler = EventHandler<ScreenStart> { handler.sendEmptyMessage(MSG_SCREEN_CHANGE) }
    private val screenStopHandler = EventHandler<ScreenStop> { handler.sendEmptyMessage(MSG_SCREEN_CHANGE) }

    // The settle baseline (the latest redraw vsync, touch or busy main thread) lives inside [settle]; we feed every activity
    // event to it via notifyActivity rather than holding the per-source timestamps here.
    private val settle = SettleTracker(scheduler, ::currentThresholdMs) { onSettled() }

    // Runs only while a focal moment is open; each block is reported on the main thread and hops onto the Vitals thread, its duration
    // carried in the message's arg1.
    private val probe: MainThreadProbe? = probeFactory?.invoke(
        MainThreadProbe.BlockCallback { _, durationMs ->
            handler.sendMessage(handler.obtainMessage(MSG_BLOCK, durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), 0))
        },
    )

    private var state = State.None

    // The start of the moment's window, back-dated to cover the touch-down that opened it, any frame in flight when it opened, or a
    // janky frame group it counts.
    private var windowStartNanos = 0L
    private var windowStartEpochMs = 0L
    private var touchHeld = false
    private var reportMarked = false

    // When the moment times out: its latest input plus [timeoutMs], on the `uptimeMillis` timebase. Checked on any activity that keeps
    // a moment open (a frame, or a late main-thread check), so there's nothing scheduled for the timeout.
    private var cutoffMs = 0L
    private var settledEndNanos = 0L
    private var mainThreadCheckPending = false
    private var mainThreadCheckPostedMs = 0L

    // Written on the main thread, then read on the Vitals thread after the check hops back.
    @Volatile
    private var mainThreadCheckRanMs = 0L
    private var closed = false

    // The latest touch-down's event and processed times, written on the main thread before its hop is posted. A second touch-down
    // before the Vitals thread runs the first's hop overwrites them, so that moment takes the later touch-down's timing; accepted,
    // as it needs a whole tap to fit inside one hop.
    @Volatile
    private var pendingDownEventMs = 0L

    @Volatile
    private var pendingDownProcessedMs = 0L

    @WorkerThread
    override fun onFrame(
        vsyncNanos: Long,
        frameDispatchNanos: Long,
        jankNanos: Long,
        stuckNanos: Long,
        expectedFrames: Int,
    ) {
        when (state) {
            State.Open, State.Settling -> if (!endIfTimedOut(vsyncNanos)) {
                continueWithFrame(vsyncNanos, frameDispatchNanos)
            }

            State.Settled -> if (vsyncNanos - settledEndNanos < idleThresholdMs.millisToNanos() &&
                vsyncNanos < cutoffMs.millisToNanos()
            ) {
                // Frame is contiguous with the settle, so it continues the moment.
                startProbe()
                continueWithFrame(vsyncNanos, frameDispatchNanos)
            } else {
                // Idle gap before this frame, or it's past the cut-off: the moment went quiet first, so it ends at its settle, before
                // any capture sees this orphan frame.
                endSettled()
            }

            State.None -> {}
        }
    }

    @WorkerThread
    private fun continueWithFrame(vsyncNanos: Long, frameDispatchNanos: Long) {
        state = State.Open
        // focal moments are expected to cover whole frame groups, interactions, main thread blocks, etc.
        // as such: when a focal moment is started mid-frame, we backdate it to the frame dispatch time - even though we get the frame data
        // at the end (vsync) time.
        backdateTo(frameDispatchNanos)
        settle.notifyActivity(vsyncNanos.nanosToMillis())
    }

    @WorkerThread
    private fun startOrContinue(openedByDown: Boolean) {
        when (state) {
            State.Settled -> {
                // A touch after the settle is a fresh interaction.
                endSettled()
                startFocalMoment(openedByDown)
            }

            State.Open, State.Settling -> {
                val nowMs = nowMs()
                state = State.Open
                touchHeld = true
                cutoffMs = nowMs + timeoutMs
                settle.notifyActivity(nowMs)
            }

            State.None -> startFocalMoment(openedByDown)
        }
    }

    @WorkerThread
    private fun handleTouchEnd() {
        touchHeld = false
        cutoffMs = nowMs() + timeoutMs
        // The threshold just dropped from held to idle, moving the deadline earlier; re-post so the settle
        // runs on the shorter idle window rather than waiting out the original held one.
        if (state == State.Open) {
            settle.reschedule()
        }
    }

    @WorkerThread
    private fun handleScreenChange() {
        // End a settled moment, or interrupt an open one. Startup opens nothing.
        when (state) {
            State.Settled -> endSettled()
            // end at the last activity, not now, so the idle gap before the interruption isn't counted
            State.Open, State.Settling -> end(FocalOutcome.Interrupted, endNanos = settle.lastActivityMs.millisToNanos())
            State.None -> {}
        }
    }

    @WorkerThread
    private fun startFocalMoment(openedByDown: Boolean) {
        val nowMs = nowMs()
        // read once, as the main thread overwrites them on the next touch-down
        val inputEventMs = if (openedByDown) pendingDownEventMs else FocalMomentStart.NO_INPUT
        val inputProcessedMs = if (openedByDown) pendingDownProcessedMs else FocalMomentStart.NO_INPUT
        cutoffMs = nowMs + timeoutMs
        windowStartNanos = nowMs.millisToNanos()
        windowStartEpochMs = clock.now()
        state = State.Open
        touchHeld = true
        reportMarked = false
        eventBus.emit(
            FocalMomentStart.KEY,
            FocalMomentStart(
                openedUptimeNanos = windowStartNanos,
                openedEpochMs = windowStartEpochMs,
                inputEventUptimeMs = inputEventMs,
                inputProcessedUptimeMs = inputProcessedMs,
            ),
        )
        if (openedByDown) {
            // the moment covers the touch from when the user made it, not from when it reached the Vitals thread
            backdateTo(minOf(inputEventMs, inputProcessedMs).millisToNanos())
        }
        // Started on the Vitals thread, not at the touch-down's processing time, so hop latency is never reported as a block.
        startProbe()
        settle.notifyActivity(nowMs)
    }

    @WorkerThread
    override fun markForReport() {
        if (state != State.None) {
            reportMarked = true
        }
    }

    @WorkerThread
    private fun startProbe() {
        if (!closed) {
            probe?.start()
        }
    }

    // The only check on whether a block belongs to a moment: the probe stops when a moment settles, but a report already on its
    // way to the Vitals thread can still arrive after.
    @WorkerThread
    private fun handleBlock(durationMs: Long) {
        if (state == State.Open || state == State.Settling) {
            eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(durationMs))
        }
    }

    /**
     * Shifts the start epoch by the same amount as the window's start, so the end stays put. A capture calls it so the moment covers
     * everything it counts, such as a janky frame group already in progress when it opened.
     */
    @WorkerThread
    override fun backdateTo(startNanos: Long) {
        if (state != State.None && startNanos < windowStartNanos) {
            windowStartEpochMs -= (windowStartNanos - startNanos).nanosToMillis()
            windowStartNanos = startNanos
        }
    }

    /**
     * Invoked by [settle] when the moment has been quiet for the current threshold. It only settles once the main thread has run a
     * check posted behind whatever it's doing now. A late callback after the moment already ended is ignored.
     */
    @WorkerThread
    private fun onSettled() {
        if (state != State.Open) {
            return
        }
        state = State.Settling
        // A check still on its way to or from the main thread answers for this settle too.
        if (!mainThreadCheckPending) {
            mainThreadCheckPending = true
            mainThreadCheckPostedMs = nowMs()
            scheduler.postToMain(mainThreadCheckRunnable)
        }
    }

    @MainThread
    private fun runMainThreadCheck() {
        mainThreadCheckRanMs = SystemClock.uptimeMillis()
        handler.sendEmptyMessage(MSG_MAIN_THREAD_CHECKED)
    }

    @WorkerThread
    private fun handleMainThreadChecked() {
        mainThreadCheckPending = false
        // Activity since the settle continued the moment, or it already ended.
        if (state != State.Settling) {
            return
        }
        val ranMs = mainThreadCheckRanMs
        if (ranMs - mainThreadCheckPostedMs >= idleThresholdMs) {
            // The main thread was busy for at least the idle threshold: that's activity, so the moment continues, unless it ran
            // past the cut-off.
            if (!endIfTimedOut(ranMs.millisToNanos())) {
                state = State.Open
                settle.notifyActivity(ranMs)
            }
        } else {
            settleAt(endNanos = settle.lastActivityMs.millisToNanos())
        }
    }

    @WorkerThread
    private fun currentThresholdMs(): Long = if (touchHeld) heldIdleThresholdMs else idleThresholdMs

    /**
     * Settles the moment at [endNanos], holding back its end until the next signal shows whether a late frame continues it.
     */
    @WorkerThread
    private fun settleAt(endNanos: Long) {
        settledEndNanos = endNanos
        state = State.Settled
        settle.cancel()
        probe?.stop()
    }

    /**
     * Ends the moment as timed out at its cut-off if activity at [activityNanos] is at or past it, returning whether it did.
     */
    @WorkerThread
    private fun endIfTimedOut(activityNanos: Long): Boolean {
        val cutoffNanos = cutoffMs.millisToNanos()
        if (activityNanos < cutoffNanos) {
            return false
        }
        end(FocalOutcome.Timeout, cutoffNanos)
        return true
    }

    /**
     * Ends a settled moment at its settle.
     */
    @WorkerThread
    private fun endSettled() = end(FocalOutcome.Settled, settledEndNanos)

    @WorkerThread
    private fun end(outcome: FocalOutcome, endNanos: Long) {
        state = State.None
        settle.cancel()
        probe?.stop()
        eventBus.emit(
            FocalMomentEnd.KEY,
            FocalMomentEnd(FocalMomentType.Interaction, outcome, windowStartNanos, windowStartEpochMs, endNanos, reportMarked),
        )
    }

    /**
     * Handles every hop onto the Vitals thread, by its `what`.
     */
    @WorkerThread
    override fun handleMessage(msg: Message): Boolean {
        when (msg.what) {
            MSG_TOUCH_DOWN -> startOrContinue(openedByDown = true)
            MSG_TOUCH_MOVE -> startOrContinue(openedByDown = false)
            MSG_TOUCH_END -> handleTouchEnd()
            MSG_SCREEN_CHANGE -> handleScreenChange()
            MSG_BLOCK -> handleBlock(msg.arg1.toLong())
            MSG_MAIN_THREAD_CHECKED -> handleMainThreadChecked()
            MSG_CLOSE -> handleClose()
            else -> return false
        }
        return true
    }

    /**
     * Starts handling touch and screen events.
     */
    fun subscribe() {
        eventBus.addHandler(TOUCH_EVENTS, touchHandler)
        eventBus.addHandler(ScreenStart.KEY, screenStartHandler)
        eventBus.addHandler(ScreenStop.KEY, screenStopHandler)
    }

    /**
     * Stops handling touch and screen events, then stops the main-thread probe on the Vitals thread and keeps it stopped, so no
     * probe message outlives the tracker.
     */
    override fun close() {
        eventBus.removeHandler(TOUCH_EVENTS, touchHandler)
        eventBus.removeHandler(ScreenStart.KEY, screenStartHandler)
        eventBus.removeHandler(ScreenStop.KEY, screenStopHandler)
        handler.sendEmptyMessage(MSG_CLOSE)
    }

    @WorkerThread
    private fun handleClose() {
        closed = true
        probe?.stop()
    }

    private fun nowMs(): Long = SystemClock.uptimeMillis()

    private companion object {
        // The `what` of each hop onto the Vitals thread.
        const val MSG_TOUCH_DOWN = 1
        const val MSG_TOUCH_MOVE = 2
        const val MSG_TOUCH_END = 3
        const val MSG_SCREEN_CHANGE = 4
        const val MSG_BLOCK = 5
        const val MSG_MAIN_THREAD_CHECKED = 6
        const val MSG_CLOSE = 7
    }

    /**
     * Where the focal moment is in its life.
     */
    private enum class State {

        /**
         * No focal moment is open.
         */
        None,

        /**
         * A focal moment is open, and will settle once it's quiet for the current threshold.
         */
        Open,

        /**
         * The open moment has been quiet for the current threshold, and a round trip through the main thread is checking that the
         * main thread isn't busy before it settles.
         */
        Settling,

        /**
         * The moment has settled at [settledEndNanos], but its end is held back until the next signal, because a late frame
         * contiguous with the settle continues it.
         */
        Settled,
    }
}
