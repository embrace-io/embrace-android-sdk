// Target path: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/session/C4_ActivityProcessLifecycleTrackerRedTeamTest.kt
// Run command: ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.session.C4_ActivityProcessLifecycleTrackerRedTeamTest"
package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.content.Context
import android.os.Process
import io.embrace.android.embracesdk.fakes.FakeApplication
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeProcessStateListener
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityLifecycleRelay
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class C4_ActivityProcessLifecycleTrackerRedTeamTest {

    private lateinit var application: FakeApplication
    private lateinit var listener: FakeProcessStateListener
    private var processes: List<RunningAppProcessInfo>? = null
    private lateinit var pendingTasks: MutableList<Pair<Runnable, Long>>
    private lateinit var eventBus: EventBus

    @Before
    fun setUp() {
        application = FakeApplication()
        eventBus = EventBus(FakeErrorHandler())
        pendingTasks = mutableListOf()
        listener = FakeProcessStateListener()
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_CACHED)
    }

    // Finding 1A (fails at c9e594e9d): late start in MainActivity.onResume() during SplashActivity -> MainActivity
    @Test
    fun `late start with new activity context stays foreground when previous activity stops`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val splashActivity = TestActivity()
        val mainActivity = TestActivity()

        // Android delivers Splash.onPause -> Main.onCreate -> Main.onStart -> Main.onResume -> Splash.onStop.
        // SDK starts in Main.onResume() with MainActivity as startupContext; Main.onStart() already happened.
        val tracker = createTracker(startupContext = mainActivity)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        // Splash.onStop() arrives on the next frame idle while MainActivity is live in the foreground.
        eventBus.emit(ActivityLifecycle.STOPPED, splashActivity)
        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(0, listener.backgroundCount.get())
    }

    // Finding 1B (fails at c9e594e9d): late start with applicationContext + translucent/multi-window Activity B
    @Test
    fun `late start with application context stays foreground after translucent activity starts and stops`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val translucentActivity = TestActivity()

        // Activity A is already started; SDK starts late with applicationContext.
        val tracker = createTracker(startupContext = application)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        // Translucent Activity B starts over A (A never stops) and is then dismissed.
        eventBus.emit(ActivityLifecycle.STARTED, translucentActivity)
        eventBus.emit(ActivityLifecycle.STOPPED, translucentActivity)
        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(0, listener.backgroundCount.get())
    }

    // Finding 4 (fails at c9e594e9d): background-thread register() racing main-thread STARTED fires duplicate onForeground()
    @Test
    fun `concurrent register and activity start reports foreground only once`() {
        var duplicateObserved = false
        repeat(500) {
            if (duplicateObserved) {
                return@repeat
            }
            val bus = EventBus(FakeErrorHandler())
            val localListener = FakeProcessStateListener()
            val tracker = ActivityProcessLifecycleTracker(
                eventBus = bus,
                startupContext = application,
                postDelayed = { _, _ -> },
                removeCallbacks = {},
                runningAppProcesses = {
                    listOf(
                        RunningAppProcessInfo().apply {
                            pid = Process.myPid()
                            importance = RunningAppProcessInfo.IMPORTANCE_CACHED
                        },
                    )
                },
            )
            val barrier = CyclicBarrier(2)
            val activity = TestActivity()
            val startThread = thread(start = true) {
                barrier.await(2, TimeUnit.SECONDS)
                tracker.register(localListener)
            }
            barrier.await(2, TimeUnit.SECONDS)
            bus.emit(ActivityLifecycle.STARTED, activity)
            startThread.join(2_000)

            if (localListener.foregroundCount.get() > 1) {
                duplicateObserved = true
            }
        }
        assertEquals("Duplicate onForeground() observed during concurrent register()", false, duplicateObserved)
    }

    // Finding 5 (documents regression from #5130): foreground importance with no activity stays foreground forever
    @Test
    fun `headless foreground-importance process without activities stays foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val tracker = createTracker(startupContext = application)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
    }

    // Edge case 1: null startupContext counts as background
    @Test
    fun `null startup context counts as background`() {
        val tracker = createTracker(startupContext = null)
        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(0, listener.foregroundCount.get())
    }

    // Edge case 5: same activity instance started twice then stopped once transitions to background
    @Test
    fun `same activity started twice then stopped once transitions to background`() {
        val tracker = createTracker()
        val activity = TestActivity()
        eventBus.emit(ActivityLifecycle.STARTED, activity)
        eventBus.emit(ActivityLifecycle.STARTED, activity)
        eventBus.emit(ActivityLifecycle.STOPPED, activity)
        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(1, listener.backgroundCount.get())
    }

    // Edge case 9: runningAppProcesses throwing or missing current pid falls back to live activity
    @Test
    fun `throwing runningAppProcesses falls back to live activity context`() {
        val tracker = ActivityProcessLifecycleTracker(
            eventBus = eventBus,
            startupContext = TestActivity(),
            postDelayed = { runnable, delayMs -> pendingTasks.add(runnable to delayMs) },
            removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
            runningAppProcesses = { throw SecurityException("denied") },
        ).apply { register(listener) }

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(1, listener.foregroundCount.get())
    }

    @Test
    fun `runningAppProcesses without current pid falls back to live activity context`() {
        processes = listOf(
            RunningAppProcessInfo().apply {
                pid = Process.myPid() + 999
                importance = RunningAppProcessInfo.IMPORTANCE_CACHED
            },
        )
        val tracker = createTracker(startupContext = TestActivity())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    // Edge case 10: ActivityLifecycleRelay.close() failure is tracked as DeregistrationFail
    @Test
    fun `relay close failure is tracked as deregistration fail`() {
        val failure = IllegalStateException("unregister failed")
        val throwingApp = object : Application() {
            override fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) = throw failure
        }
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        ActivityLifecycleRelay(throwingApp, EventBus(errorHandler), errorHandler).close()

        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.DeregistrationFail.toString(), error.msg)
        assertSame(failure, error.throwable)
    }

    // Edge case 18: configuration change where replacement starts past 700ms reports background then foreground
    @Test
    fun `replacement activity starting after 700ms reports background then foreground`() {
        val tracker = createTracker()
        val first = TestActivity()
        val replacement = TestActivity()

        eventBus.emit(ActivityLifecycle.STARTED, first)
        eventBus.emit(ActivityLifecycle.STOPPED, first)
        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)
        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(1, listener.backgroundCount.get())

        eventBus.emit(ActivityLifecycle.STARTED, replacement)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(2, listener.foregroundCount.get())
    }

    // Edge case 20: rapid stop, start, stop, start within debounce window stays foreground
    @Test
    fun `rapid stop start cycles within debounce window stay foreground`() {
        val tracker = createTracker()
        val a = TestActivity()
        val b = TestActivity()
        val c = TestActivity()

        eventBus.emit(ActivityLifecycle.STARTED, a)
        eventBus.emit(ActivityLifecycle.STOPPED, a)
        eventBus.emit(ActivityLifecycle.STARTED, b)
        eventBus.emit(ActivityLifecycle.STOPPED, b)
        eventBus.emit(ActivityLifecycle.STARTED, c)
        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
    }

    // Edge case 26: debounce boundary 699ms vs 700ms
    @Test
    fun `debounce does not trigger at 699ms and triggers at 700ms`() {
        val tracker = createTracker()
        val activity = TestActivity()
        eventBus.emit(ActivityLifecycle.STARTED, activity)
        eventBus.emit(ActivityLifecycle.STOPPED, activity)

        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS - 1)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(0, listener.backgroundCount.get())

        elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)
        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(1, listener.backgroundCount.get())
    }

    // Edge case 36: ActivityLifecycleRelay.register() called twice adds callback twice
    @Test
    fun `relay register called once adds single callback`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val relay = ActivityLifecycleRelay(application, eventBus, errorHandler)
        relay.register()
        assertEquals(1, application.lifecycleCallbacks.size)
        relay.close()
        assertTrue(application.lifecycleCallbacks.isEmpty())
    }

    private fun createTracker(
        startupContext: Context? = application,
        registerTracker: Boolean = true,
    ): ActivityProcessLifecycleTracker = ActivityProcessLifecycleTracker(
        eventBus = eventBus,
        startupContext = startupContext,
        postDelayed = { runnable, delayMs -> pendingTasks.add(runnable to delayMs) },
        removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
        runningAppProcesses = { processes },
    ).apply {
        if (registerTracker) {
            register(listener)
        }
    }

    private fun elapse(ms: Long) {
        val due = pendingTasks.filter { it.second <= ms }
        pendingTasks.removeAll(due)
        due.forEach { it.first.run() }
    }

    private fun setProcessImportance(importance: Int) {
        processes = listOf(
            RunningAppProcessInfo().apply {
                pid = Process.myPid()
                this.importance = importance
            },
        )
    }

    private class TestActivity : Activity() {
        override fun isFinishing(): Boolean = false
        override fun isDestroyed(): Boolean = false
    }
}
