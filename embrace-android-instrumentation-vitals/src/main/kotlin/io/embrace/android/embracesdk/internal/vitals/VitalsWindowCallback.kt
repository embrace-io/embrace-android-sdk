package io.embrace.android.embracesdk.internal.vitals

import android.os.Build
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.Window
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * The channel every touch [MotionEvent] a [VitalsWindowCallback] dispatches is emitted on, on the main thread. The event is the
 * platform's own, so a touch allocates nothing; it's recycled once dispatch ends, so handlers read what they need from it straight
 * away and never keep it.
 */
internal val TOUCH_EVENTS: EventKey<MotionEvent> = EventKey()

/**
 * Wraps a [Window.Callback] to report the signals captured from touch dispatch, as [TOUCH_EVENTS] on [eventBus], and window focus,
 * to [navigationListener]. Delegates every call to the original callback.
 */
internal class VitalsWindowCallback(
    private val delegate: Window.Callback,
    eventBus: EventBus,
    navigationListener: NavigationListener,
    errors: OnceUiCallbackErrorTracker,
    private val versionChecker: VersionChecker,
) : Window.Callback by delegate, AutoCloseable {

    // nulled on close so that a window outliving the SDK does not retain them
    @Volatile
    private var eventBus: EventBus? = eventBus

    @Volatile
    private var navigationListener: NavigationListener? = navigationListener

    @Volatile
    private var errors: OnceUiCallbackErrorTracker? = errors

    override fun close() {
        eventBus = null
        navigationListener = null
        errors = null
    }

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        // the bus guards its handlers, so emitting needs no guard of its own
        if (event != null) {
            eventBus?.emit(TOUCH_EVENTS, event)
        }
        return delegate.dispatchTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        val listener = navigationListener ?: return delegate.onWindowFocusChanged(hasFocus)
        try {
            // gaining focus marks the end of the open transition; extends an in-flight screen load past the animation tail
            if (hasFocus) {
                listener.onWindowFocused()
            }
        } catch (exc: Throwable) {
            errors?.track(exc)
        }

        delegate.onWindowFocusChanged(hasFocus)
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        if (versionChecker.isAtLeast(Build.VERSION_CODES.O)) {
            delegate.onPointerCaptureChanged(hasCapture)
        }
    }

    override fun onProvideKeyboardShortcuts(
        data: List<KeyboardShortcutGroup?>?,
        menu: Menu?,
        deviceId: Int,
    ) {
        if (versionChecker.isAtLeast(Build.VERSION_CODES.N)) {
            delegate.onProvideKeyboardShortcuts(data, menu, deviceId)
        }
    }
}
