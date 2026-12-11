package io.embrace.android.embracesdk.internal.vitals

import android.view.MotionEvent
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler

/**
 * Test double that records the signals delivered to it as a [NavigationListener] and [FrameListener], and each touch event's
 * `(actionMasked, eventTime)` emitted on any [EventBus] it has [subscribe]d to.
 */
internal class FakeSignalListener : NavigationListener, FrameListener {
    val touches = mutableListOf<Pair<Int, Long>>()
    var windowFocusedCount = 0
    val navigationStarts = mutableListOf<Pair<String?, Long>>()
    val navigationEnds = mutableListOf<Pair<String?, Long>>()

    /** Each frame's `(jankNanos, expectedFrames)`, in delivery order. */
    val frames = mutableListOf<Pair<Long, Int>>()

    /** Each frame's `stuckNanos`, in delivery order. */
    val stuckNanos = mutableListOf<Long>()

    // copied while the event is dispatched, as it's recycled after
    private val touchHandler = EventHandler<MotionEvent> { touches += it.actionMasked to it.eventTime }

    fun subscribe(eventBus: EventBus) {
        eventBus.addHandler(TOUCH_EVENTS, touchHandler)
    }

    override fun onFrame(vsyncNanos: Long, frameDispatchNanos: Long, jankNanos: Long, stuckNanos: Long, expectedFrames: Int) {
        frames += jankNanos to expectedFrames
        this.stuckNanos += stuckNanos
    }
    override fun onNavigationStart(screenName: String?, eventTime: Long) { navigationStarts += screenName to eventTime }
    override fun onNavigationEnd(screenName: String?, eventTime: Long) { navigationEnds += screenName to eventTime }
    override fun onWindowFocused() { windowFocusedCount++ }
}
