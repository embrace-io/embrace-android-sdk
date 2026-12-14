package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.Context
import android.os.Process
import io.embrace.android.embracesdk.fakes.FakeApplication
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeProcessStateListener
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Red-team cases for C4, the activity-callback process lifecycle tracker. Belongs beside
 * ActivityProcessLifecycleTrackerTest, whose harness it copies:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/session/
 *
 * Run: ./gradlew :embrace-android-core:testDebugUnitTest --tests "*ActivityProcessLifecycleTrackerRedTeamTest"
 *
 * The first four tests assert what androidx's ProcessLifecycleOwner, the 9.5.0 default, reports for the
 * same sequence, and are expected to FAIL at c9e594e9d. The rest are expected to pass. None compiles at
 * 9.5.0, where the tracker took an Application and registered its own callbacks.
 */
internal class ActivityProcessLifecycleTrackerRedTeamTest {

    private lateinit var application: FakeApplication
    private lateinit var listener: FakeProcessStateListener
    private var processes: List<RunningAppProcessInfo>? = null
    private var processLookup: (Context) -> List<RunningAppProcessInfo>? = { processes }
    private lateinit var pendingTasks: MutableList<Pair<Runnable, Long>>
    private lateinit var eventBus: EventBus

    @Before
    fun before() {
        application = FakeApplication()
        eventBus = EventBus(FakeErrorHandler())
        pendingTasks = mutableListOf()
        listener = FakeProcessStateListener()
        processLookup = { processes }
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_CACHED)
    }

    // ---- expected to fail at c9e594e9d ----

    /**
     * C4 case 38. Cold start for an activity that calls finish() in onCreate (a no-display trampoline): the platform
     * calls onCreate then onDestroy, with no onStart or onStop. The SDK starts in Application.onCreate, where the
     * process importance is already IMPORTANCE_FOREGROUND.
     */
    @Test
    fun `a launching activity that finishes in onCreate does not leave the process in the foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val tracker = createTracker()

        buildActivity().destroy()
        elapse(ONE_HOUR_MS)

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(1, listener.backgroundCount.get())
    }

    /**
     * C4 cases 38 and 42. A process that reports IMPORTANCE_FOREGROUND without ever showing an activity, as one
     * hosting a provider or service bound by the app on top does on API 29 and later (PROCESS_STATE_BOUND_TOP).
     */
    @Test
    fun `a foreground-importance process that never starts an activity does not stay in the foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val tracker = createTracker()

        elapse(ONE_HOUR_MS)

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    /**
     * C4 cases 27 and 31. Late start from the application context with two activities already started
     * (multi-window, activity embedding, a translucent activity over another). One of them stops.
     */
    @Test
    fun `a late start with two started activities stays in the foreground when one of them stops`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val first = buildActivity()
        buildActivity() // second, started before the SDK and still showing
        val tracker = createTracker()

        first.stop()
        elapseDebounce()

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    /**
     * C4 cases 3 and 21. The start context is an activity that is not started (stopped in the back stack, or its
     * stop ran on the main thread before a background-thread start registered). The activity in front then stops.
     */
    @Test
    fun `a start context that is not a started activity does not hold the foreground after the visible one stops`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val stoppedStartContext = buildActivity()
        val tracker = createTracker(startupContext = stoppedStartContext.get())

        buildActivity().start().stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    // ---- expected to pass ----

    /** C4 case 1. */
    @Test
    fun `a null start context counts as background`() {
        val tracker = createTracker(startupContext = null)

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(0, listener.foregroundCount.get())
    }

    /** C4 case 9. */
    @Test
    fun `a process importance lookup that throws falls back to the start context`() {
        processLookup = { throw SecurityException("no access") }

        assertEquals(ProcessState.Foreground, createTracker(startupContext = buildActivity().get()).getProcessState())
        assertEquals(ProcessState.Background, createTracker(startupContext = application).getProcessState())
    }

    /** C4 case 9. */
    @Test
    fun `a process list without this pid falls back to the start context`() {
        processes = listOf(
            RunningAppProcessInfo().also {
                it.pid = Process.myPid() + 1
                it.importance = RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            },
        )

        assertEquals(ProcessState.Foreground, createTracker(startupContext = buildActivity().get()).getProcessState())
        assertEquals(ProcessState.Background, createTracker(startupContext = application).getProcessState())
    }

    /** C4 case 13. */
    @Test
    fun `a listener that throws from onForeground does not stop later transitions`() {
        // the bus reports a handler that throws as an SDK error, which the default fake rethrows
        eventBus = EventBus(FakeErrorHandler(throwOnSdkError = false))
        var foregrounds = 0
        var backgrounds = 0
        val throwing = object : ProcessStateListener {
            override fun onForeground() {
                foregrounds++
                error("listener failure")
            }

            override fun onBackground() {
                backgrounds++
            }
        }
        val tracker = createTracker(registerTracker = false).apply { register(throwing) }

        val activity = buildActivity().start()
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        activity.stop()
        elapseDebounce()

        assertEquals(1, foregrounds)
        assertEquals(1, backgrounds)
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    /** C4 case 18. */
    @Test
    fun `a replacement activity that starts after the debounce reports background then foreground`() {
        val tracker = createTracker()
        buildActivity().start().stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())

        buildActivity().start()

        assertEquals(2, listener.foregroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    /** C4 case 20. */
    @Test
    fun `stop start stop start inside one debounce window reports no background`() {
        val tracker = createTracker()
        val activity = buildActivity().start()

        activity.stop()
        activity.start()
        activity.stop()
        activity.start()
        elapseDebounce()

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    /** C4 case 25. */
    @Test
    fun `callbacks after the bus stops and before the tracker closes change nothing`() {
        val tracker = createTracker()
        val activity = buildActivity().start()

        eventBus.stop()
        activity.stop()
        elapseDebounce()

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        tracker.close()
    }

    /** C4 case 26. */
    @Test
    fun `background is not reported at 699 ms and is reported at 700 ms`() {
        createTracker()
        buildActivity().start().stop()

        elapse(699)
        assertEquals(0, listener.backgroundCount.get())

        elapse(700)
        assertEquals(1, listener.backgroundCount.get())
    }

    private fun createTracker(
        startupContext: Context? = application,
        registerTracker: Boolean = true,
    ): ActivityProcessLifecycleTracker = ActivityProcessLifecycleTracker(
        eventBus,
        startupContext,
        postDelayed = { runnable, delayMs -> pendingTasks.add(runnable to delayMs) },
        removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
        runningAppProcesses = { processLookup(it) },
    ).apply {
        if (registerTracker) {
            register(listener)
        }
    }

    private fun buildActivity(): TestActivityController = TestActivityController(TestActivity())

    private fun elapseDebounce() = elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)

    private fun elapse(ms: Long) {
        val due = pendingTasks.filter { it.second <= ms }
        pendingTasks.removeAll(due)
        due.forEach { it.first.run() }
    }

    private fun setProcessImportance(importance: Int) {
        processes = listOf(
            RunningAppProcessInfo().also {
                it.pid = Process.myPid()
                it.importance = importance
            },
        )
    }

    private inner class TestActivityController(private val activity: TestActivity) {
        fun get(): TestActivity = activity

        fun start() = apply { eventBus.emit(ActivityLifecycle.STARTED, activity) }

        fun stop() = apply { eventBus.emit(ActivityLifecycle.STOPPED, activity) }

        fun destroy() = apply { eventBus.emit(ActivityLifecycle.DESTROYED, activity) }
    }

    private class TestActivity : Activity() {
        override fun isFinishing(): Boolean = false

        override fun isDestroyed(): Boolean = false
    }

    private companion object {
        const val ONE_HOUR_MS = 60 * 60 * 1000L
    }
}
