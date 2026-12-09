package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.app.Application
import android.view.MotionEvent
import android.view.Window
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity

@RunWith(AndroidJUnit4::class)
internal class VitalsWindowCallbackTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var eventBus: EventBus
    private val focalCallbacks = FakeSignalListener()
    private lateinit var callback: VitalsWindowCallback
    private var delegateCalls = 0
    private var delegateFocusChanges = 0

    @Before
    fun setUp() {
        val application: Application = ApplicationProvider.getApplicationContext()
        args = FakeInstrumentationArgs(application)
        eventBus = EventBus(args.errorHandler)
        focalCallbacks.subscribe(eventBus)
        val activity = buildActivity(Activity::class.java).setup().get()
        val delegate = object : Window.Callback by activity.window.callback {
            override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
                delegateCalls++
                return true
            }

            override fun onWindowFocusChanged(hasFocus: Boolean) {
                delegateFocusChanges++
            }
        }
        callback = VitalsWindowCallback(
            delegate = delegate,
            eventBus = eventBus,
            navigationListener = focalCallbacks,
            errors = OnceUiCallbackErrorTracker(args.errorHandler),
            versionChecker = args.versionChecker,
        )
    }

    @Test
    fun `every touch event is emitted as it's dispatched, then forwarded to the delegate`() {
        val result = dispatch(MotionEvent.ACTION_DOWN, eventTime = 1_234L)
        dispatch(MotionEvent.ACTION_MOVE, eventTime = 1_250L)
        dispatch(MotionEvent.ACTION_UP, eventTime = 1_300L)
        dispatch(MotionEvent.ACTION_CANCEL, eventTime = 1_400L)

        assertTrue(result)
        assertEquals(4, delegateCalls)
        val expected = listOf(
            MotionEvent.ACTION_DOWN to 1_234L,
            MotionEvent.ACTION_MOVE to 1_250L,
            MotionEvent.ACTION_UP to 1_300L,
            MotionEvent.ACTION_CANCEL to 1_400L,
        )
        assertEquals(expected, focalCallbacks.touches)
        assertTrue(args.errorHandler.errorMessages.isEmpty())
    }

    @Test
    fun `gaining window focus is reported and forwards to the delegate`() {
        callback.onWindowFocusChanged(true)

        assertEquals(1, focalCallbacks.windowFocusedCount)
        assertEquals(1, delegateFocusChanges)
    }

    @Test
    fun `losing window focus is not reported but still forwards to the delegate`() {
        callback.onWindowFocusChanged(false)

        assertEquals(0, focalCallbacks.windowFocusedCount)
        assertEquals(1, delegateFocusChanges)
    }

    @Test
    fun `closed callback reports nothing but still forwards to the delegate`() {
        callback.close()
        assertTrue(dispatch(MotionEvent.ACTION_DOWN))
        dispatch(MotionEvent.ACTION_MOVE)
        dispatch(MotionEvent.ACTION_UP)
        callback.onWindowFocusChanged(true)

        assertEquals(3, delegateCalls)
        assertEquals(1, delegateFocusChanges)
        assertTrue(focalCallbacks.touches.isEmpty())
        assertEquals(0, focalCallbacks.windowFocusedCount)
    }

    @Test
    fun `null event forwards to the delegate`() {
        val windowCallback: Window.Callback = callback
        assertTrue(windowCallback.dispatchTouchEvent(null))

        assertEquals(1, delegateCalls)
        assertTrue(focalCallbacks.touches.isEmpty())
    }

    @Test
    fun `a navigation listener that throws repeatedly tracks one error and still forwards to the delegate`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val throwing = object : NavigationListener {
            override fun onWindowFocused() = error("boom")
        }
        callback = VitalsWindowCallback(
            delegate = callback,
            eventBus = eventBus,
            navigationListener = throwing,
            errors = OnceUiCallbackErrorTracker(errorHandler),
            versionChecker = args.versionChecker,
        )
        repeat(3) { callback.onWindowFocusChanged(true) }

        assertEquals(3, delegateFocusChanges)
        assertEquals(listOf(SdkErrorType.UiCallbackFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    private fun dispatch(action: Int, eventTime: Long = 0L): Boolean {
        val event = MotionEvent.obtain(0L, eventTime, action, 1f, 1f, 0)
        try {
            return callback.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
