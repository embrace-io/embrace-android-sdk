// Target path: embrace-android-instrumentation-androidx-navigation/src/test/kotlin/io/embrace/android/embracesdk/instrumentation/androidx/navigation/internal/NavControllerTrackerRedTeamTest.kt
// Run command: ./gradlew :embrace-android-instrumentation-androidx-navigation:testDebugUnitTest --tests "io.embrace.android.embracesdk.instrumentation.androidx.navigation.internal.NavControllerTrackerRedTeamTest"
package io.embrace.android.embracesdk.instrumentation.androidx.navigation.internal

import androidx.fragment.app.FragmentActivity
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavGraphNavigator
import androidx.navigation.testing.TestNavHostController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import java.lang.ref.WeakReference

@RunWith(AndroidJUnit4::class)
internal class NavControllerTrackerRedTeamTest {

    private lateinit var eventBus: EventBus
    private lateinit var tracker: NavControllerTracker
    private lateinit var activity: FragmentActivity
    private lateinit var refs: MutableList<WeakReference<NavController>>
    private lateinit var events: MutableList<String>

    @Before
    fun setUp() {
        eventBus = EventBus(FakeErrorHandler())
        refs = mutableListOf()
        events = mutableListOf()
        eventBus.addHandler(ScreenStart.KEY) { events.add("start:${it.name}") }
        eventBus.addHandler(ScreenStop.KEY) { events.add("stop:${it.reason.value}") }
        tracker = NavControllerTracker(eventBus, FakeClock(), FakeErrorHandler()) { c ->
            WeakReference(c).also { refs.add(it) }
        }
        tracker.onDataCaptureEnabled()
        activity = buildActivity(FragmentActivity::class.java).setup().get()
    }

    // Finding 8: When an earlier NavController is collected and a replacement attaches on the same Activity,
    // the earlier destination's ScreenStop is never emitted (violating ScreenStart's pairing contract and leaking its screenTag stamps).
    // Fails at c9e594e9d.
    @Test
    fun `Finding 8 replacing a collected NavController should stop the previous navigation screen before starting the next`() {
        tracker.trackNavigation(activity, createController("login"))
        refs.single().clear() // simulate GC collecting old NavController
        tracker.trackNavigation(activity, createController("main"))

        assertEquals(
            "Expected login screen to be stopped before main starts",
            listOf("start:login", "stop:navigated", "start:main"),
            events,
        )
    }

    private fun createController(destination: String): NavController =
        TestNavHostController(ApplicationProvider.getApplicationContext()).apply {
            val nav = navigatorProvider.getNavigator(NavGraphNavigator::class.java)
            graph = nav.createDestination().apply {
                addDestination(NavDestination("test").apply { route = destination })
                setStartDestination(destination)
            }
        }
}
