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
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Belongs beside ActivityProcessLifecycleTrackerTest, whose helpers it copies. Each test states what androidx's
 * ProcessLifecycleOwner reports for the same sequence, and fails against the tracker as it stands.
 */
internal class ActivityProcessLifecycleTrackerRedTeamTest {

    private lateinit var application: FakeApplication
    private lateinit var listener: FakeProcessStateListener
    private var processes: List<RunningAppProcessInfo>? = null
    private lateinit var pendingTasks: MutableList<Pair<Runnable, Long>>
    private lateinit var eventBus: EventBus
    private var nowMs = 0L
    private val postedAtMs = mutableMapOf<Runnable, Long>()

    @Before
    fun before() {
        application = FakeApplication()
        eventBus = EventBus(FakeErrorHandler())
        pendingTasks = mutableListOf()
        listener = FakeProcessStateListener()
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
    }

    @Test
    fun `F7 a foreground process whose launching activity finishes in onCreate returns to the background`() {
        // SDK started in Application.onCreate of a process launched for an activity that finishes without starting
        val tracker = createTracker()
        val trampoline = TestActivity()

        eventBus.emit(ActivityLifecycle.DESTROYED, trampoline)
        elapseDebounce()

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(1, listener.backgroundCount.get())
    }

    @Test
    fun `F7 a foreground process in which no activity ever starts has a way back to the background`() {
        // as a process the top app binds a service in: IMPORTANCE_FOREGROUND and no activity of its own
        val tracker = createTracker()

        elapseDebounce()

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `F8 closing a translucent activity over another one that started before registration stays in the foreground`() {
        // late start with the application context: A is started, translucent B is started above it
        val bottom = TestActivity()
        val translucent = TestActivity()
        val tracker = createTracker()

        eventBus.emit(ActivityLifecycle.STOPPED, translucent)
        eventBus.emit(ActivityLifecycle.DESTROYED, translucent)
        elapseDebounce()

        // A never stopped, so it is still showing
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        eventBus.emit(ActivityLifecycle.STOPPED, bottom)
    }

    @Test
    fun `F8 starting from a translucent activity over another started one stays in the foreground when it closes`() {
        val translucent = TestActivity()
        val tracker = createTracker(startupContext = translucent)

        eventBus.emit(ActivityLifecycle.STOPPED, translucent)
        eventBus.emit(ActivityLifecycle.DESTROYED, translucent)
        elapseDebounce()

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `F10 background is reported 700 ms after the last pause, as androidx does, not after the last stop`() {
        val tracker = createTracker()
        val activity = TestActivity()
        eventBus.emit(ActivityLifecycle.STARTED, activity)
        eventBus.emit(ActivityLifecycle.RESUMED, activity)

        // the user leaves: the activity pauses at t=0 and stops 300 ms later
        nowMs = 0
        eventBus.emit(ActivityLifecycle.PAUSED, activity)
        nowMs = 300
        eventBus.emit(ActivityLifecycle.STOPPED, activity)

        // androidx's ProcessLifecycleOwner posts its 700 ms delay at the pause
        nowMs = ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS
        runDueTasks()

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    private fun runDueTasks() {
        val due = pendingTasks.filter { (postedAtMs[it.first] ?: 0L) + it.second <= nowMs }
        pendingTasks.removeAll(due)
        due.forEach { it.first.run() }
    }

    private fun createTracker(startupContext: Context? = application): ActivityProcessLifecycleTracker =
        ActivityProcessLifecycleTracker(
            eventBus,
            startupContext,
            postDelayed = { runnable, delayMs ->
                pendingTasks.add(runnable to delayMs)
                postedAtMs[runnable] = nowMs
            },
            removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
            runningAppProcesses = { processes },
        ).apply { register(listener) }

    private fun elapseDebounce() {
        val due = pendingTasks.filter { it.second <= ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS }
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

    private class TestActivity : Activity() {
        override fun isFinishing(): Boolean = false

        override fun isDestroyed(): Boolean = false
    }
}
