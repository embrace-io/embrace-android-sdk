package io.embrace.android.embracesdk.internal.vitals.focalmoment

import android.os.SystemClock
import android.view.MotionEvent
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
import io.embrace.android.embracesdk.internal.vitals.responsiveness.InteractionResponsivenessReporter
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessReporter
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessResult

/**
 * Tracks the smoothness of a focal moment — framerate quality while the user is actively engaged. A
 * focal moment opens on a touch-down and ends when the interaction goes quiet (no redraw, no touch) for
 * the idle threshold; each frame's jank is fed to [reporter], which emits a [SmoothnessResult] on close.
 *
 * The whole state machine runs on the Vitals handler thread: [onFrame] is delivered there, the settle
 * timeout elapses there, and the main-thread touch and screen events hop onto it via `scheduler.post`, so
 * the state needs no synchronization.
 */
internal class FocalMomentTracker(
    private val scheduler: VitalsScheduler,
    private val reporter: SmoothnessReporter,
    private val clock: Clock,
    // Touch and screen events are handled from it once subscribed; focal moment start and end events are emitted on it, on the
    // Vitals thread.
    private val eventBus: EventBus,
    private val idleThresholdMs: Long = DEFAULT_IDLE_THRESHOLD_MS,
    private val heldIdleThresholdMs: Long = DEFAULT_HELD_IDLE_THRESHOLD_MS,
    // Only non-null when interaction responsiveness is captured; called on the Vitals thread.
    private val responsivenessReporter: InteractionResponsivenessReporter? = null,
    // Only non-null when interaction responsiveness is captured; builds the probe that reports main-thread blocks.
    probeFactory: ((MainThreadProbe.BlockCallback) -> MainThreadProbe)? = null,
) : FrameListener, AutoCloseable {

    // Reused hop Runnable instances (main thread -> Vitals thread); allocate them here to make certain they're off the hot path
    private val touchDownRunnable = Runnable { startOrResume(openedByDown = true) }
    private val touchMoveRunnable = Runnable { startOrResume(openedByDown = false) }
    private val touchEndRunnable = Runnable { handleTouchEnd() }
    private val screenChangeRunnable = Runnable { handleScreenChange() }
    private val closeRunnable = Runnable { handleClose() }

    // Every handler is called on the emitting (main) thread, so each only hops onto the Vitals thread. The touch handler runs while
    // the event is dispatched, so it reads what it needs from it straight away.
    private val touchHandler = EventHandler<MotionEvent> { event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pendingDownEventMs = event.eventTime
                pendingDownProcessedMs = SystemClock.uptimeMillis()
                scheduler.post(touchDownRunnable)
            }

            MotionEvent.ACTION_MOVE -> scheduler.post(touchMoveRunnable)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> scheduler.post(touchEndRunnable)
        }
    }

    // A screen from any source starting or stopping interrupts the open focal moment.
    private val screenStartHandler = EventHandler<ScreenStart> { scheduler.post(screenChangeRunnable) }
    private val screenStopHandler = EventHandler<ScreenStop> { scheduler.post(screenChangeRunnable) }

    // The settle baseline (the latest of redraw vsync / move) lives inside [settle]; we feed every activity
    // event to it via notifyActivity rather than holding the per-source timestamps here.
    private val settle = SettleTracker(scheduler, ::currentThresholdMs, ::onSettled)

    // Runs only while a focal moment is capturing; each block is reported on the main thread and hops onto the Vitals thread.
    private val probe: MainThreadProbe? = probeFactory?.invoke(
        MainThreadProbe.BlockCallback { endUptimeMs, durationMs -> scheduler.post { handleBlock(endUptimeMs, durationMs) } },
    )

    private var capturing = false
    private var held = false
    private var focalMomentStartNanos = 0L
    private var focalMomentStartEpochMs = 0L
    private var interacting = false
    private var bufferedEndNanos = 0L
    private var closed = false

    // The latest touch-down's event and processed times, written on the main thread before its hop is posted. A second touch-down
    // before the Vitals thread runs the first's hop overwrites them, so that moment takes the later touch-down's timing; accepted,
    // as it needs a whole tap to fit inside one hop.
    @Volatile
    private var pendingDownEventMs = 0L

    @Volatile
    private var pendingDownProcessedMs = 0L

    // The earlier of the opening touch-down's event and processing times, or NO_DOWN_EVENT if a move opened the moment.
    private var downStartMs = NO_DOWN_EVENT

    @WorkerThread
    override fun onFrame(vsyncNanos: Long, frameDispatchNanos: Long, jankNanos: Long, expectedFrames: Int) {
        if (capturing) {
            recordFrame(frameDispatchNanos, jankNanos)
            settle.notifyActivity(vsyncNanos.nanosToMillis())
        } else if (held) {
            if (vsyncNanos - bufferedEndNanos < idleThresholdMs.millisToNanos()) {
                // Frame is contiguous with the buffered settle: resume capturing so its jank is included.
                held = false
                capturing = true
                startProbe()
                recordFrame(frameDispatchNanos, jankNanos)
                settle.notifyActivity(vsyncNanos.nanosToMillis())
            } else {
                // Idle gap before this frame: emit the buffered settle and discard the orphan frame.
                flushHeld()
            }
        }
    }

    @WorkerThread
    private fun startOrResume(openedByDown: Boolean) {
        if (held) {
            // Emit the buffered result, then open a fresh interaction.
            flushHeld()
            startFocalMoment(openedByDown)
        } else if (capturing) {
            interacting = true
            settle.notifyActivity(nowMs())
        } else {
            startFocalMoment(openedByDown)
        }
    }

    @WorkerThread
    private fun handleTouchEnd() {
        interacting = false
        // The threshold just dropped from held to idle, moving the deadline earlier; re-post so the settle
        // runs on the shorter idle window rather than waiting out the original held one.
        if (capturing) {
            settle.reschedule()
        }
    }

    @WorkerThread
    private fun handleScreenChange() {
        // Flush a buffered settle or interrupt an open focal moment. Startup opens nothing.
        if (held) {
            flushHeld()
        } else if (capturing) {
            // end at the last activity, not now, so the idle gap before the interruption isn't counted
            completeFocalMoment(FocalOutcome.INTERRUPTED, endNanos = settle.lastActivityMs.millisToNanos())
        }
    }

    @WorkerThread
    private fun startFocalMoment(openedByDown: Boolean) {
        val nowMs = nowMs()
        focalMomentStartNanos = nowMs.millisToNanos()
        focalMomentStartEpochMs = clock.now()
        held = false
        interacting = true
        capturing = true
        reporter.onFocalMomentStart()
        // read once, so the start event and the responsiveness timing agree even if a later touch-down overwrites them
        val inputEventMs = if (openedByDown) pendingDownEventMs else FocalMomentStart.NO_INPUT
        val inputProcessedMs = if (openedByDown) pendingDownProcessedMs else FocalMomentStart.NO_INPUT
        if (responsivenessReporter != null) {
            if (openedByDown) {
                downStartMs = minOf(inputEventMs, inputProcessedMs)
                responsivenessReporter.onFocalMomentStart(maxOf(inputProcessedMs - inputEventMs, 0L))
            } else {
                downStartMs = NO_DOWN_EVENT
                responsivenessReporter.onFocalMomentStart(null)
            }
        }
        eventBus.emit(
            FocalMomentStart.KEY,
            FocalMomentStart(
                openedUptimeNanos = focalMomentStartNanos,
                openedEpochMs = focalMomentStartEpochMs,
                inputEventUptimeMs = inputEventMs,
                inputProcessedUptimeMs = inputProcessedMs,
            ),
        )
        // Started on the Vitals thread, not at the touch-down's processing time, so hop latency is never reported as a block.
        startProbe()
        settle.notifyActivity(nowMs)
    }

    @WorkerThread
    private fun startProbe() {
        if (!closed) {
            probe?.start()
        }
    }

    @WorkerThread
    private fun handleBlock(endUptimeMs: Long, durationMs: Long) {
        if (held) {
            // The report trailed the settle check that held the moment; the block is activity, so resume.
            held = false
            capturing = true
            startProbe()
        } else if (!capturing) {
            return
        }
        responsivenessReporter?.onBlock(durationMs)
        settle.notifyActivity(endUptimeMs)
    }

    @WorkerThread
    private fun recordFrame(frameDispatchNanos: Long, jankNanos: Long) {
        // A jank frame is counted in full, so the moment must also cover the render that produced it. We
        // back-date the start to when the engine dispatched the frame's work, if that predates the
        // moment, shifting the reported start epoch by the same amount so the end stays put.
        if (frameDispatchNanos < focalMomentStartNanos) {
            focalMomentStartEpochMs -= (focalMomentStartNanos - frameDispatchNanos).nanosToMillis()
            focalMomentStartNanos = frameDispatchNanos
        }

        reporter.onFocalMomentFrame(jankNanos)
    }

    /**
     * Invoked by [settle] when the interaction has been quiet for the current threshold: buffer the settle
     * at the last activity baseline. A late callback after the moment already closed is ignored.
     */
    @WorkerThread
    private fun onSettled(lastActivityMs: Long) {
        if (!capturing) {
            return
        }
        // A blocked main thread renders nothing, so wait for the probe's block report rather than settle mid-block.
        if (probe?.isOverdue(nowMs()) == true) {
            return
        }
        enterHeld(endNanos = lastActivityMs.millisToNanos())
    }

    @WorkerThread
    private fun currentThresholdMs(): Long = if (interacting) heldIdleThresholdMs else idleThresholdMs

    /**
     * Emits a buffered settled result if one is pending.
     */
    @WorkerThread
    private fun flushHeld() {
        if (held) {
            completeFocalMoment(FocalOutcome.SETTLED, bufferedEndNanos)
        }
    }

    @WorkerThread
    private fun completeFocalMoment(outcome: FocalOutcome, endNanos: Long) {
        if (!capturing && !held) {
            return
        }
        capturing = false
        held = false
        settle.cancel()
        probe?.stop()
        eventBus.emit(
            FocalMomentEnd.KEY,
            FocalMomentEnd(FocalMomentType.INTERACTION, outcome, focalMomentStartNanos, focalMomentStartEpochMs, endNanos),
        )
        val durationMs = (endNanos - focalMomentStartNanos).nanosToMillis()
        reporter.onFocalMomentEnd(outcome, focalMomentStartEpochMs, durationMs)
        if (responsivenessReporter != null) {
            val startNanos = if (downStartMs == NO_DOWN_EVENT) focalMomentStartNanos else downStartMs.millisToNanos()
            responsivenessReporter.onFocalMomentEnd(
                outcome = outcome,
                startTimeMs = focalMomentStartEpochMs + (startNanos - focalMomentStartNanos).nanosToMillis(),
                durationMs = (endNanos - startNanos).nanosToMillis(),
            )
        }
    }

    /**
     * Buffers a tentative settle and awaits the emit event.
     */
    @WorkerThread
    private fun enterHeld(endNanos: Long) {
        bufferedEndNanos = endNanos
        capturing = false
        held = true
        settle.cancel()
        probe?.stop()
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
        scheduler.post(closeRunnable)
    }

    @WorkerThread
    private fun handleClose() {
        closed = true
        probe?.stop()
    }

    private fun nowMs(): Long = SystemClock.uptimeMillis()

    companion object {
        const val DEFAULT_IDLE_THRESHOLD_MS = 100L

        /**
         * The "press and hold" threshold, if we don't get a "move" event (which we really should) within this time we consider the
         * interaction / focal moment settled.
         */
        const val DEFAULT_HELD_IDLE_THRESHOLD_MS = 500L

        private const val NO_DOWN_EVENT = -1L
    }
}
