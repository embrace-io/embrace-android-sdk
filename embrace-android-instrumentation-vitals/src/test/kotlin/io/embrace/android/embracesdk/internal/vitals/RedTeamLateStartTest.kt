package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric

/**
 * Red-team reproduction, expected to FAIL at 618d0b782.
 *
 * Belongs at: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/
 * Run with:   copy into the module, then ./gradlew verify --continue (the only Gradle run the repository's AGENTS.md allows)
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamLateStartTest {

    /**
     * The SDK is started once an Activity is already resumed, as when `Embrace.start()` is called from a resumed Activity or by a
     * hybrid runtime after launch. ActivityProcessLifecycleTracker allows for this ("The SDK is frequently started from an
     * activity"); the screen source does not.
     */
    @Test
    fun `F44 an Activity already resumed when the SDK starts has a screen start for its screen stop`() {
        val application: Application = ApplicationProvider.getApplicationContext()
        val args = FakeInstrumentationArgs(application, sessionPartIdSupplier = { "part" })
        val activity = Robolectric.buildActivity(Activity::class.java).setup() // resumed before the SDK starts

        application.registerActivityLifecycleCallbacks(BusRelay(args.eventBus)) // the SDK's ActivityLifecycleRelay
        ScreenDataSource(args).onDataCaptureEnabled()
        activity.pause()

        assertEquals(
            listOf("screen_start", "screen_stop"),
            args.destination.createdSpans.single().events.map { it.name },
        )
    }

    /** Relays the callbacks ActivityScreenSource handles onto [eventBus], as the SDK's ActivityLifecycleRelay does. */
    private class BusRelay(private val eventBus: EventBus) : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreResumed(activity: Activity) = eventBus.emit(ActivityLifecycle.PRE_RESUMED, activity)
        override fun onActivityResumed(activity: Activity) = eventBus.emit(ActivityLifecycle.RESUMED, activity)
        override fun onActivityPaused(activity: Activity) = eventBus.emit(ActivityLifecycle.PAUSED, activity)
        override fun onActivityPostPaused(activity: Activity) = eventBus.emit(ActivityLifecycle.POST_PAUSED, activity)
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}
