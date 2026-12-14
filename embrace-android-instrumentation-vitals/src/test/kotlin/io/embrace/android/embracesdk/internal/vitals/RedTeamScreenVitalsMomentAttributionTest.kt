package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityCreated
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.VitalsConfig
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf

/**
 * Red-team case V17 through the real wiring of [VitalsDataSource]: the real focal moment tracker on the real `emb-vitals` thread,
 * the collector and the screen vitals writer. Set up as `VitalsDataSourceTest` is; belongs beside it.
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamScreenVitalsMomentAttributionTest {

    private val mainLooper = shadowOf(Looper.getMainLooper())

    /**
     * A tap leaves the first Activity: its moment is open when the Activity pauses and its screen stops. The stop is handled on the
     * main thread, where the writer reads the screen's totals, and the tracker ends the moment on the Vitals thread afterwards.
     * The second Activity's screen starts only once it has been created and reaches resume, by which time the Vitals thread has
     * long handled the interruption. `ScreenVitalsWriter` says such a moment "lands on the screen snapshotted next".
     */
    @Test
    fun `a moment that a tap leaving an Activity opens is counted on one of the two Activity screens`() {
        val (dataSource, args) = createDataSource()
        dataSource.onDataCaptureEnabled()
        val first = buildActivity(Activity::class.java).setup()
        mainLooper.idle()
        dataSource.idleVitalsThread()
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("first", ScreenSource.Activity, 1, 0L, screenTag = first.get()))
        dataSource.idleVitalsThread()

        first.get().touch(MotionEvent.ACTION_DOWN)
        first.get().touch(MotionEvent.ACTION_UP)
        dataSource.idleVitalsThread()

        first.pause()
        val firstStop = ScreenStop(ScreenSource.Activity, 1, 0L, ScreenStop.Reason.Hidden, screenTag = first.get())
        args.eventBus.emit(ScreenStop.KEY, firstStop)
        // the Vitals thread handles the interruption while the main thread goes on to create the second Activity
        dataSource.idleVitalsThread()

        val second = buildActivity(Activity::class.java).setup()
        mainLooper.idle()
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("second", ScreenSource.Activity, 2, 0L, screenTag = second.get()))
        dataSource.idleVitalsThread()
        second.pause()
        val secondStop = ScreenStop(ScreenSource.Activity, 2, 0L, ScreenStop.Reason.Hidden, screenTag = second.get())
        args.eventBus.emit(ScreenStop.KEY, secondStop)
        dataSource.idleVitalsThread()

        val counted = listOf(firstStop, secondStop).sumOf {
            it.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS]?.toLong() ?: 0L
        }
        assertEquals("the interrupted moment is counted on one of the two screens", 1L, counted)
        dataSource.onDataCaptureDisabled()
    }

    private fun createDataSource(): Pair<VitalsDataSource, FakeInstrumentationArgs> {
        val application: Application = ApplicationProvider.getApplicationContext()
        val errorHandler = FakeErrorHandler()
        val args = FakeInstrumentationArgs(
            application,
            errorHandler = errorHandler,
            eventBus = EventBus(errorHandler),
            telemetryService = FakeInternalTelemetryService(),
            systemServiceSupplier = { null },
        )
        application.registerActivityLifecycleCallbacks(BusRelay(args.eventBus))
        args.configService.config = EmbraceConfig(
            autoDataCapture = { AutoDataCaptureConfig() },
            vitals = { VitalsConfig(spanLimit = { 10 }) },
        )
        return VitalsDataSource(args) to args
    }

    private fun VitalsDataSource.idleVitalsThread() = shadowOf(checkNotNull(vitalsScheduler).handler.looper).idle()

    private fun Activity.touch(action: Int, eventTime: Long = SystemClock.uptimeMillis()) {
        val event = MotionEvent.obtain(eventTime, eventTime, action, 0f, 0f, 0)
        window.callback.dispatchTouchEvent(event)
        event.recycle()
    }

    /**
     * Relays the callbacks [VitalsActivityListener] handles onto [eventBus], as the SDK's relay does.
     */
    private class BusRelay(private val eventBus: EventBus) : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
            eventBus.emit(ActivityLifecycle.CREATED, ActivityCreated(activity, savedInstanceState))

        override fun onActivityResumed(activity: Activity) = eventBus.emit(ActivityLifecycle.RESUMED, activity)

        override fun onActivityPaused(activity: Activity) = eventBus.emit(ActivityLifecycle.PAUSED, activity)

        override fun onActivityStarted(activity: Activity) {}

        override fun onActivityStopped(activity: Activity) {}

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

        override fun onActivityDestroyed(activity: Activity) {}
    }
}
