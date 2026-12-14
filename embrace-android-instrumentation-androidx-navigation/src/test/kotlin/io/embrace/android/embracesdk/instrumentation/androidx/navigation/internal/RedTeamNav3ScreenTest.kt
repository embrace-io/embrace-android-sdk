package io.embrace.android.embracesdk.instrumentation.androidx.navigation.internal

import android.app.Activity
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Red-team case for C10 with Nav 3: the hooks `rememberObservedBackStack` calls when an Activity attaches a back stack and when its
 * top route changes. Belongs beside `AndroidxNavigationInstrumentationProviderTest`.
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamNav3ScreenTest {

    /**
     * `ScreenSource.Navigation` is "a navigation library within an Activity, such as androidx-navigation". A Nav 2 destination
     * change stops the previous navigation screen and starts the next (`NavControllerTracker.onDestinationChanged`); a Nav 3 top
     * route change is the same event for the app.
     */
    @Test
    fun `a Nav 3 back stack route change stops the previous navigation screen and starts the next`() {
        val args = FakeInstrumentationArgs()
        val screens = CopyOnWriteArrayList<String>()
        args.eventBus.addHandler(ScreenStart.KEY) { if (it.source == ScreenSource.Navigation) screens.add("start ${it.name}") }
        args.eventBus.addHandler(ScreenStop.KEY) { if (it.source == ScreenSource.Navigation) screens.add("stop ${it.reason}") }
        val activity = buildActivity(Activity::class.java).setup().get()
        val source = checkNotNull(AndroidxNavigationInstrumentationProvider().register(args)())
        source.onDataCaptureEnabled()

        attachBackStack(activity)
        onBackStackDestinationChange(activity, "home")
        onBackStackDestinationChange(activity, "details")

        source.onDataCaptureDisabled()
        assertEquals(listOf("start home", "stop Navigated", "start details"), screens)
    }
}
