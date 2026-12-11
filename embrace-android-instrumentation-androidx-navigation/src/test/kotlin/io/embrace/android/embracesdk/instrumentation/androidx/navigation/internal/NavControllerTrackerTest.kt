package io.embrace.android.embracesdk.instrumentation.androidx.navigation.internal

import android.R.id.content
import android.app.Activity
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph
import androidx.navigation.NavGraphNavigator
import androidx.navigation.createGraph
import androidx.navigation.fragment.FragmentNavigator
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.fragment.fragment
import androidx.navigation.testing.TestNavHostController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.concurrency.runConcurrently
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal.ScreenChanged
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal.ScreenSourceAttached
import io.embrace.android.embracesdk.internal.arch.navigation.getId
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
internal class NavControllerTrackerTest {

    private lateinit var clock: FakeClock
    private lateinit var eventBus: EventBus
    private lateinit var signals: MutableList<NavigationSignal>
    private lateinit var tracker: NavControllerTracker
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var activity: FragmentActivity
    private lateinit var controllerRefs: MutableList<WeakReference<NavController>>

    private val attached get() = signals.filterIsInstance<ScreenSourceAttached>()
    private val screenChanges get() = signals.filterIsInstance<ScreenChanged>()

    @Before
    fun setUp() {
        clock = FakeClock()
        errorHandler = FakeErrorHandler()
        signals = CopyOnWriteArrayList()
        eventBus = EventBus(errorHandler)
        eventBus.addHandler(NavigationSignal.KEY) { signals.add(it) }
        controllerRefs = CopyOnWriteArrayList()
        tracker = NavControllerTracker(eventBus, clock, errorHandler) { controller ->
            WeakReference(controller).also { controllerRefs.add(it) }
        }
        activity = createActivity()
    }

    @Test
    fun `tracking activity with nav controller produces attached and screen change signals`() {
        tracker.trackNavigation(activity)
        assertEquals(1, attached.size)
        assertEquals(1, screenChanges.size)
        assertEquals("home", screenChanges[0].name)
    }

    @Test
    fun `track on activity with no nav controller produces no signals`() {
        tracker.trackNavigation(buildActivity(Activity::class.java).setup().get())
        assertTrue(signals.isEmpty())
    }

    @Test
    fun `track on FragmentActivity without NavHostFragment produces no signals`() {
        tracker.trackNavigation(buildActivity(FragmentActivity::class.java).setup().get())
        assertTrue(signals.isEmpty())
    }

    @Test
    fun `calling track twice on same activity does not produce duplicate signals`() {
        tracker.trackNavigation(activity)
        tracker.trackNavigation(activity)
        assertEquals(1, attached.size)
    }

    @Test
    fun `tracking different activity instances produces signals naming each`() {
        val anotherActivity = createActivity()
        tracker.trackNavigation(activity)
        tracker.trackNavigation(anotherActivity)
        assertEquals(listOf(activity.getId(), anotherActivity.getId()), attached.map { it.instanceId })
        assertEquals(listOf(activity.getId(), anotherActivity.getId()), screenChanges.map { it.instanceId })
    }

    @Test
    fun `destination screen name falls back to label when route is null`() {
        val labelActivity = createActivity(::graphWithRoutelessDestinationWithLabel)
        tracker.trackNavigation(labelActivity)
        assertEquals("My Home", screenChanges[0].name)
    }

    @Test
    fun `destination screen name falls back to navigatorName when route and label are null`() {
        val idActivity = createActivity(::graphWithDestinationWithoutRouteAndLabel)
        tracker.trackNavigation(idActivity)
        assertEquals("fragment", screenChanges[0].name)
    }

    @Test
    fun `tracking NavController explicitly produces signals for the provided activity`() {
        tracker.trackNavigation(activity, createTestNavController())
        assertEquals(1, attached.size)
        assertEquals("home", screenChanges[0].name)
    }

    @Test
    fun `activity will always be associated with the first NavController it tracks`() {
        val first = createTestNavController("foo")
        tracker.trackNavigation(activity, first)
        tracker.trackNavigation(activity, createTestNavController("bar"))
        tracker.trackNavigation(activity)
        assertEquals(1, attached.size)
        assertEquals(listOf("foo"), screenChanges.map { it.name })
    }

    @Test
    fun `explicit tracking will be ignored if activity has already been discovered`() {
        tracker.trackNavigation(activity)
        tracker.trackNavigation(activity, createTestNavController("foo"))
        assertEquals(1, attached.size)
        assertEquals(listOf("home"), screenChanges.map { it.name })
    }

    @Test
    fun `a NavController is tracked once the one tracked before it is collected`() {
        tracker.trackNavigation(activity, createTestNavController("foo"))
        controllerRefs.single().clear()
        tracker.trackNavigation(activity, createTestNavController("bar"))
        assertEquals(2, attached.size)
        assertEquals(listOf("foo", "bar"), screenChanges.map { it.name })
    }

    @Test
    fun `a NavController is tracked once however it is reached`() {
        tracker.trackNavigation(activity)
        tracker.trackNavigation(activity, activity.navHostController())
        tracker.trackNavigation(activity)
        assertEquals(1, attached.size)
        assertEquals(listOf("home"), screenChanges.map { it.name })
    }

    @Test
    fun `a NavHostFragment added after the activity first resumes is tracked`() {
        val laterActivity = buildActivity(FragmentActivity::class.java).setup().get()
        tracker.trackNavigation(laterActivity)
        assertTrue(signals.isEmpty())

        addNavHostFragment(laterActivity)
        tracker.trackNavigation(laterActivity)
        assertEquals(1, attached.size)
        assertEquals(listOf("home"), screenChanges.map { it.name })
    }

    @Test
    fun `each destination change stops the previous navigation screen and starts the next`() {
        val screens = recordScreens()
        tracker.onDataCaptureEnabled()

        val controller = createTestNavController("foo", "bar")
        tracker.trackNavigation(activity, controller)
        controller.navigate("bar")

        val id = activity.getId()
        assertEquals(
            listOf("start foo Navigation $id tag0", "stop Navigated Navigation $id tag0", "start bar Navigation $id tag0"),
            screens,
        )
        assertEquals(listOf("foo", "bar"), screenChanges.map { it.name })
    }

    @Test
    fun `the navigation screen stays open across pauses and stops when its activity is destroyed`() {
        val screens = recordScreens()
        tracker.onDataCaptureEnabled()
        tracker.trackNavigation(activity, createTestNavController("foo"))

        eventBus.emit(ActivityLifecycle.PAUSED, activity)
        eventBus.emit(ActivityLifecycle.RESUMED, activity)
        eventBus.emit(ActivityLifecycle.DESTROYED, activity)
        eventBus.emit(ActivityLifecycle.DESTROYED, activity)

        val id = activity.getId()
        assertEquals(listOf("start foo Navigation $id tag0", "stop Hidden Navigation $id tag0"), screens)
    }

    @Test
    fun `destroying an activity with no navigation screen stops nothing`() {
        val screens = recordScreens()
        tracker.onDataCaptureEnabled()
        eventBus.emit(ActivityLifecycle.DESTROYED, activity)
        assertTrue(screens.isEmpty())
    }

    @Test
    fun `activity destruction is ignored after capture is disabled`() {
        val screens = recordScreens()
        tracker.onDataCaptureEnabled()
        tracker.trackNavigation(activity, createTestNavController("foo"))
        tracker.onDataCaptureDisabled()
        eventBus.emit(ActivityLifecycle.DESTROYED, activity)
        assertEquals(listOf("start foo Navigation ${activity.getId()} tag0"), screens)
    }

    @Test
    fun `destination changes are not reported after capture is disabled`() {
        val controller = createTestNavController("foo", "bar")
        tracker.trackNavigation(activity, controller)
        assertEquals(listOf("foo"), screenChanges.map { it.name })

        tracker.onDataCaptureDisabled()
        controller.navigate("bar")
        assertEquals(listOf("foo"), screenChanges.map { it.name })

        tracker.onDataCaptureEnabled()
        controller.navigate("foo")
        assertEquals(listOf("foo", "foo"), screenChanges.map { it.name })
    }

    @Test
    fun `tracking is ignored after capture is disabled`() {
        tracker.onDataCaptureDisabled()
        tracker.trackNavigation(activity)
        tracker.trackNavigation(activity, createTestNavController())
        assertTrue(signals.isEmpty())
    }

    @Test
    fun `error during tracking is logged and does not crash`() {
        val errorLogger = FakeErrorHandler(throwOnSdkError = false)
        tracker = NavControllerTracker(eventBus, clock, errorLogger)
        tracker.trackNavigation(buildActivity(BrokenNavActivity::class.java).setup().get())
        assertTrue(signals.isEmpty())
        assertTrue(
            errorLogger.sdkErrorMessages.any {
                it.msg == SdkErrorType.NavControllerTrackingFail.toString()
            },
        )
    }

    @Test
    fun `concurrent trackNavigation calls attach once and log no error`() {
        val threadCount = 8
        val rounds = 25
        // an explicit controller means only the activity's identity is used, so it doesn't need to go through its lifecycle
        val pairs = List(rounds) {
            buildActivity(FragmentActivity::class.java).get() to createTestNavController()
        }

        // a fresh activity and controller per round, so every round races a first-time attach
        pairs.forEach { (roundActivity, controller) ->
            runConcurrently(threadCount) {
                tracker.trackNavigation(roundActivity, controller)
            }
        }

        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
        pairs.forEach { (roundActivity, _) ->
            assertEquals(1, attached.count { it.instanceId == roundActivity.getId() })
            assertEquals(1, screenChanges.count { it.instanceId == roundActivity.getId() })
        }
    }

    /** Records each screen start and stop, naming its tag by the order the tag was first seen, so a stop shows its start's tag. */
    private fun recordScreens(): MutableList<String> = CopyOnWriteArrayList<String>().also { screens ->
        val tags = IdentityHashMap<Any, Int>()
        fun tagName(tag: Any?): String = synchronized(tags) {
            tag?.let { "tag${tags.getOrPut(it) { tags.size }}" } ?: "no tag"
        }
        eventBus.addHandler(ScreenStart.KEY) {
            screens.add("start ${it.name} ${it.source} ${it.screenId} ${tagName(it.screenTag)}")
        }
        eventBus.addHandler(ScreenStop.KEY) {
            screens.add("stop ${it.reason} ${it.source} ${it.screenId} ${tagName(it.screenTag)}")
        }
    }

    private fun createActivity(
        navGraphProvider: (navController: NavController) -> NavGraph = ::homeGraph,
    ): FragmentActivity = buildActivity(FragmentActivity::class.java).setup().get().apply {
        addNavHostFragment(this, navGraphProvider)
    }

    private fun addNavHostFragment(
        activity: FragmentActivity,
        navGraphProvider: (navController: NavController) -> NavGraph = ::homeGraph,
    ) {
        val navHostFragment = NavHostFragment()
        activity.supportFragmentManager
            .beginTransaction()
            .add(content, navHostFragment)
            .commitNow()
        navHostFragment.navController.graph = navGraphProvider(navHostFragment.navController)
    }

    private fun FragmentActivity.navHostController(): NavController =
        supportFragmentManager.fragments.filterIsInstance<NavHostFragment>().single().navController

    private fun homeGraph(navController: NavController): NavGraph =
        navController.createGraph(startDestination = "home") {
            fragment<Fragment>("home")
        }

    private fun graphWithRoutelessDestinationWithLabel(navController: NavController): NavGraph =
        graphWithRoutelessDestination(navController, "My Home")

    private fun graphWithDestinationWithoutRouteAndLabel(navController: NavController): NavGraph =
        graphWithRoutelessDestination(navController, null)

    private fun graphWithRoutelessDestination(
        navController: NavController,
        destinationLabel: CharSequence?,
    ): NavGraph {
        val fragmentNavigator = navController.navigatorProvider.getNavigator(FragmentNavigator::class.java)
        val routelessDestinationId = 1234
        val routelessDestination = fragmentNavigator.createDestination().apply {
            id = routelessDestinationId
            label = destinationLabel
            setClassName(Fragment::class.java.name)
        }
        return navController.createGraph(startDestination = "ignored") {
            fragment<Fragment>("ignored")
        }.apply {
            nodes.clear()
            addDestination(routelessDestination)
            setStartDestination(routelessDestinationId)
        }
    }

    private fun createTestNavController(
        startDestination: String = "home",
        vararg otherDestinations: String,
    ): NavController =
        TestNavHostController(ApplicationProvider.getApplicationContext()).apply {
            val graphNavigator = navigatorProvider.getNavigator(NavGraphNavigator::class.java)
            graph = graphNavigator.createDestination().apply {
                (listOf(startDestination) + otherDestinations).forEach { destination ->
                    addDestination(NavDestination("testNavDestination").apply { route = destination })
                }
                setStartDestination(startDestination)
            }
        }

    private class BrokenNavActivity : FragmentActivity() {
        override fun getSupportFragmentManager(): androidx.fragment.app.FragmentManager {
            throw RuntimeException("Broken fragment manager")
        }
    }
}
