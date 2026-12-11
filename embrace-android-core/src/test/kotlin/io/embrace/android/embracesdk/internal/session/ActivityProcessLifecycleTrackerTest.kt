package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import io.embrace.android.embracesdk.fakes.FakeApplication
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeProcessStateListener
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Covers the ActivityLifecycleCallbacks-based implementation, i.e. deciding when a transition
 * happened by counting started activities, and guessing the state the process is already in when
 * the SDK starts too late to observe it.
 */
internal class ActivityProcessLifecycleTrackerTest {

    private lateinit var application: FakeApplication
    private lateinit var listener: FakeProcessStateListener
    private var processes: List<RunningAppProcessInfo>? = null
    private var probeCount = 0
    private lateinit var pendingTasks: MutableList<Pair<Runnable, Long>>
    private lateinit var eventBus: EventBus

    @Before
    fun before() {
        application = FakeApplication()
        eventBus = EventBus(FakeErrorHandler())
        pendingTasks = mutableListOf()
        listener = FakeProcessStateListener()
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_CACHED)
    }

    @Test
    fun `an application context with a backgrounded process counts as background`() {
        val tracker = createTracker()

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(0, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `an activity context in a foreground process counts as foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        val tracker = createTracker(startupContext = buildActivity().get())

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `an activity context in a background process counts as background`() {
        // an Activity that stopped before the SDK started is neither finishing nor destroyed
        val tracker = createTracker(startupContext = buildActivity().get())

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(0, listener.foregroundCount.get())

        val next = buildActivity().start()
        assertEquals(1, listener.foregroundCount.get())

        next.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `an activity context counts as foreground when the process importance can't be read`() {
        processes = null

        val tracker = createTracker(startupContext = buildActivity().get())

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `an activity wrapped in a ContextWrapper counts as foreground`() {
        processes = null
        val activity = buildActivity().get()
        val tracker = createTracker(startupContext = TestContextWrapper(TestContextWrapper(activity)))

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `a finishing activity does not count as foreground`() {
        processes = null
        val controller = buildActivity()
        controller.get().finishing = true

        val tracker = createTracker(startupContext = controller.get())

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a destroyed activity does not count as foreground`() {
        processes = null
        val controller = buildActivity()
        val activity = controller.get()
        controller.get().destroyed = true

        val tracker = createTracker(startupContext = activity)

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a foreground process counts as foreground when the context is not an activity`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        val tracker = createTracker()

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `a foreground service does not count as foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)

        val tracker = createTracker()

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a missing ActivityManager counts as background`() {
        processes = null

        val tracker = createTracker()

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `registering while already in the foreground reports a foreground transition`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        createTracker(startupContext = buildActivity().get())

        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `activity callbacks are ignored until the tracker registers`() {
        val tracker = createTracker(registerTracker = false)

        buildActivity().start()

        assertEquals(0, listener.foregroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `activity callbacks move the app between the foreground and the background`() {
        val tracker = createTracker()
        val controller = buildActivity()

        controller.start()
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        controller.stop()
        elapseDebounce()
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a background transition is not reported until the debounce elapses`() {
        val tracker = createTracker()
        val controller = buildActivity()
        controller.start()

        controller.stop()
        elapse(0)

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `a configuration change does not report a background transition`() {
        val tracker = createTracker()
        buildActivity().start().stop()

        // the replacement activity starts before the debounce elapses
        buildActivity().start()
        elapseDebounce()

        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `navigating between activities does not report a background transition`() {
        val tracker = createTracker()
        val first = buildActivity()
        val second = buildActivity()

        first.start()
        second.start()
        first.stop()
        elapseDebounce()

        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())

        second.stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `repeated activity starts do not report duplicate foreground transitions`() {
        createTracker()

        buildActivity().start()
        buildActivity().start()
        buildActivity().start()

        assertEquals(1, listener.foregroundCount.get())
    }

    @Test
    fun `stopping an activity that started before registration reports a background transition`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val controller = buildActivity().start()
        val tracker = createTracker(startupContext = controller.get())
        assertEquals(1, listener.foregroundCount.get())

        controller.stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `an activity that started before registration is detected via process importance`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val controller = buildActivity().start()
        val tracker = createTracker()
        assertEquals(1, listener.foregroundCount.get())

        controller.stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `starting from an activity whose own start is then observed still reports background`() {
        // as when the SDK starts in the activity's onCreate, before its onStart
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val controller = buildActivity()
        val tracker = createTracker(startupContext = controller.get())

        controller.start()
        controller.stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a foreground process whose launching activity starts after registration still reports background`() {
        // as when the SDK starts in Application.onCreate and the system already reports the process as foreground
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val tracker = createTracker()

        buildActivity().start().stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `destroying the startup activity after its stop was missed reports a background transition`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val startup = buildActivity()
        val tracker = createTracker(startupContext = startup.get())

        // the startup activity's stop came before registration, so it is still taken to be started after the next one stops
        val next = buildActivity().start().stop()
        next.destroy()
        elapseDebounce()
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        startup.destroy()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `destroying the startup activity while another shows stays in the foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val startup = buildActivity()
        val tracker = createTracker(startupContext = startup.get())
        val next = buildActivity().start()

        startup.destroy()
        elapseDebounce()
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        next.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
    }

    @Test
    fun `navigating away from an activity that started before registration stays in the foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val first = buildActivity().start()
        val tracker = createTracker(startupContext = first.get())
        val second = buildActivity()

        second.start()
        first.stop()
        elapseDebounce()

        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())

        second.stop()
        elapseDebounce()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `unbalanced stop callbacks do not corrupt the started activity count`() {
        val tracker = createTracker()
        val controller = buildActivity().start()

        // more stops than starts should never happen, but must not drive the count negative
        controller.stop()
        controller.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())

        // the tracker still reports subsequent transitions
        val next = buildActivity().start()
        assertEquals(2, listener.foregroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        next.stop()
        elapseDebounce()
        assertEquals(2, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `activity callbacks are ignored after the tracker closes`() {
        val tracker = createTracker()
        tracker.close()
        buildActivity().start()
        assertEquals(0, listener.foregroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `closing cancels a pending background transition`() {
        val tracker = createTracker()
        buildActivity().start().stop()
        tracker.close()
        elapseDebounce()
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `foreground is reported before a default-order started handler registered earlier runs`() {
        val foregroundCounts = mutableListOf<Int>()
        eventBus.addHandler(ActivityLifecycle.STARTED) { foregroundCounts.add(listener.foregroundCount.get()) }
        createTracker()

        buildActivity().start()
        assertEquals(listOf(1), foregroundCounts)
    }

    @Test
    fun `the importance probe is submitted rather than run on the constructing thread`() {
        val submitted = mutableListOf<Runnable>()
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val tracker = createTracker(registerTracker = false, submitProbe = submitted::add)
        assertEquals(0, probeCount)

        submitted.single().run()
        assertEquals(1, probeCount)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(1, probeCount)
    }

    @Test
    fun `reading the state before the submitted probe runs probes inline once`() {
        val submitted = mutableListOf<Runnable>()
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        createTracker(submitProbe = submitted::add)
        assertEquals(1, probeCount)
        assertEquals(1, listener.foregroundCount.get())

        submitted.single().run()
        assertEquals(1, probeCount)
    }

    @Test
    fun `an activity started after registration waits for a running probe`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val tracker = ActivityProcessLifecycleTracker(
            eventBus,
            application,
            postDelayed = { runnable, delayMs -> pendingTasks.add(runnable to delayMs) },
            removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
            runningAppProcesses = {
                probeStarted.countDown()
                releaseProbe.await()
                processes
            },
            submitProbe = { thread { it.run() } },
        )
        assertTrue(probeStarted.await(1, TimeUnit.SECONDS))

        val registration = thread { tracker.register(listener) }
        releaseProbe.countDown()
        registration.join()
        val controller = buildActivity().start()
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        controller.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    private fun createTracker(
        startupContext: Context? = application,
        registerTracker: Boolean = true,
        submitProbe: (Runnable) -> Unit = Runnable::run,
    ): ActivityProcessLifecycleTracker = ActivityProcessLifecycleTracker(
        eventBus,
        startupContext,
        postDelayed = { runnable, delayMs -> pendingTasks.add(runnable to delayMs) },
        removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
        runningAppProcesses = {
            probeCount++
            processes
        },
        submitProbe = submitProbe,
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
        var finishing = false
        var destroyed = false

        override fun isFinishing(): Boolean = finishing

        override fun isDestroyed(): Boolean = destroyed
    }

    private class TestContextWrapper(private val base: Context) : ContextWrapper(base) {
        override fun getBaseContext(): Context = base
    }
}
