package io.embrace.android.embracesdk.internal.vitals.screenload

import android.view.MotionEvent
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.FrameListener
import io.embrace.android.embracesdk.internal.vitals.NavigationListener
import io.embrace.android.embracesdk.internal.vitals.TOUCH_EVENTS
import io.embrace.android.embracesdk.internal.vitals.VitalsScheduler

/**
 * Hands [tracker] the signals a screen load needs. Taps (touch events on [eventBus] once subscribed), navigation, window focus and
 * backgrounding arrive on the main thread and hop onto the Vitals thread; frames already arrive there and pass straight on.
 */
internal class ScreenLoadRelay(
    private val scheduler: VitalsScheduler,
    private val eventBus: EventBus,
    private val tracker: ScreenLoadTracker,
) : NavigationListener, FrameListener, ProcessStateListener, AutoCloseable {

    // Reused hop Runnables for the signals that carry no data
    private val windowFocusedRunnable = Runnable { tracker.onWindowFocused() }
    private val interruptRunnable = Runnable { tracker.onInterrupt() }

    // A screen load starts at the committed tap (a touch up, not a cancel); the rest of the touch isn't part of it.
    private val touchHandler = EventHandler<MotionEvent> { event ->
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val eventTime = event.eventTime
            scheduler.post { tracker.onTap(eventTime) }
        }
    }

    /**
     * Starts handling taps.
     */
    fun subscribe() = eventBus.addHandler(TOUCH_EVENTS, touchHandler)

    /**
     * Stops handling taps.
     */
    override fun close() = eventBus.removeHandler(TOUCH_EVENTS, touchHandler)

    @MainThread
    override fun onNavigationStart(screenName: String?, eventTime: Long) =
        scheduler.post { tracker.onNavigationStart(screenName, eventTime) }

    @MainThread
    override fun onNavigationEnd(screenName: String?, eventTime: Long) =
        scheduler.post { tracker.onNavigationEnd(screenName, eventTime) }

    @MainThread
    override fun onWindowFocused() = scheduler.post(windowFocusedRunnable)

    @WorkerThread
    override fun onFrame(
        vsyncNanos: Long,
        frameDispatchNanos: Long,
        jankNanos: Long,
        stuckNanos: Long,
        expectedFrames: Int,
    ) = tracker.onFrame(vsyncNanos)

    /**
     * The app entered the background: interrupts an in-flight screen load.
     */
    @AnyThread
    override fun onBackground() {
        scheduler.post(interruptRunnable)
    }

    @AnyThread
    override fun onForeground() {}
}
