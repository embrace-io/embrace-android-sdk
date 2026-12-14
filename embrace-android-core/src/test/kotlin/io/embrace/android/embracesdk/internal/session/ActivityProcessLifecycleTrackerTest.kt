package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeProcessStateListener
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityCreated
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

internal class ActivityProcessLifecycleTrackerTest {

    private lateinit var listener: FakeProcessStateListener
    private lateinit var eventBus: EventBus
    private lateinit var delayedTasks: MutableList<Pair<Runnable, Long>>
    private lateinit var mainTasks: MutableList<Runnable>
    private lateinit var workerTasks: MutableList<Runnable>
    private var importance: Int? = IMPORTANCE_CACHED
    private var importanceReads = 0

    @Before
    fun before() {
        eventBus = EventBus(FakeErrorHandler())
        delayedTasks = mutableListOf()
        mainTasks = mutableListOf()
        workerTasks = mutableListOf()
        listener = FakeProcessStateListener()
    }

    @Test
    fun `a background process starts in the background`() {
        val tracker = createTracker(IMPORTANCE_CACHED)

        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(0, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `a foreground process starts in the foreground and reports it on registration`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)

        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(1, listener.foregroundCount.get())
    }

    @Test
    fun `a visible process starts in the foreground`() {
        assertEquals(ProcessState.Foreground, createTracker(IMPORTANCE_VISIBLE).getProcessState())
        assertEquals(1, listener.foregroundCount.get())
    }

    @Test
    fun `a foreground service starts in the background`() {
        assertEquals(ProcessState.Background, createTracker(IMPORTANCE_FOREGROUND_SERVICE).getProcessState())
    }

    @Test
    fun `an unreadable importance starts in the background`() {
        assertEquals(ProcessState.Background, createTracker(null).getProcessState())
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
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        controller.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(0, importanceReads)
    }

    @Test
    fun `a background transition is not reported until the debounce elapses`() {
        val tracker = createTracker()
        buildActivity().start().stop()

        elapse(0)

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `a configuration change does not report a background transition`() {
        val tracker = createTracker()
        buildActivity().start().stop().destroy()

        buildActivity().start()
        elapseDebounce()

        assertEquals(1, listener.foregroundCount.get())
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `navigating between activities does not report a background transition`() {
        val tracker = createTracker()
        val first = buildActivity().start()
        val second = buildActivity().start()

        first.stop()
        elapseDebounce()
        assertEquals(0, listener.backgroundCount.get())

        second.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a translucent activity finishing over an opaque one stays in the foreground`() {
        val tracker = createTracker()
        val opaque = buildActivity().start()
        buildActivity().start().stop().destroy()
        elapseDebounce()

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        opaque.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())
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
    fun `stopping an activity that started before tracking re-checks importance off the main thread`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_CACHED

        buildActivity().stop()
        elapseDebounce()
        assertEquals(0, importanceReads)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        runWorker()
        assertEquals(1, importanceReads)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        runMain()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `one of two activities started before tracking stopping stays in the foreground`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_FOREGROUND
        val bottom = buildActivity()
        val top = buildActivity()

        top.stop().destroy()
        settle()
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        importance = IMPORTANCE_CACHED
        bottom.stop()
        settle()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
        assertEquals(2, importanceReads)
    }

    @Test
    fun `an activity started before tracking stays in the foreground while a later one shows`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        val first = buildActivity()
        val second = buildActivity().start()

        first.stop()
        settle()
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(0, importanceReads)

        importance = IMPORTANCE_CACHED
        second.stop()
        settle()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a launching activity that starts after tracking still reports background`() {
        // as when the SDK starts in Application.onCreate during an activity launch
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        val launching = buildActivity().start()
        importance = IMPORTANCE_CACHED

        launching.stop()
        settle()

        assertEquals(1, listener.foregroundCount.get())
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a trampoline activity that finishes without starting reports background`() {
        // as when the SDK starts in Application.onCreate and the launching activity finishes in onCreate
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_CACHED
        val trampoline = buildActivity()

        eventBus.emit(ActivityLifecycle.CREATED, ActivityCreated(trampoline.get(), null))
        trampoline.destroy()
        settle()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a translucent activity over one that started before tracking stays in the foreground`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_FOREGROUND
        val started = buildActivity()

        buildActivity().start().stop()
        settle()
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        importance = IMPORTANCE_CACHED
        started.stop()
        settle()
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a stop after visible re-checks run out still retries a lagging re-check`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_FOREGROUND
        val started = buildActivity()
        buildActivity().start().stop()
        repeat(ActivityProcessLifecycleTracker.MAX_VISIBLE_RECHECKS + 1) { settle() }

        started.stop()
        settle()
        importance = IMPORTANCE_CACHED
        settle()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `activities that stopped before registration are caught by a check on registration`() {
        // as when the SDK starts off the main thread and the relay registers after the importance was read
        val tracker = createTracker(IMPORTANCE_FOREGROUND, registerTracker = false)
        buildActivity().start().stop()
        importance = IMPORTANCE_CACHED

        tracker.register(listener)
        settle()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `the check on registration reads importance once while UI is visible`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_FOREGROUND

        repeat(ActivityProcessLifecycleTracker.MAX_VISIBLE_RECHECKS + 1) { settle() }

        assertEquals(1, importanceReads)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `a launching activity that starts before the check on registration cancels it`() {
        createTracker(IMPORTANCE_FOREGROUND)

        buildActivity().start()
        settle()

        assertEquals(0, importanceReads)
    }

    @Test
    fun `a visible re-check is retried a bounded number of times`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_VISIBLE

        buildActivity().stop()
        repeat(ActivityProcessLifecycleTracker.MAX_VISIBLE_RECHECKS + 2) { settle() }

        assertEquals(ActivityProcessLifecycleTracker.MAX_VISIBLE_RECHECKS + 1, importanceReads)
        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
    }

    @Test
    fun `a re-check that lags the last stop backgrounds on retry`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_FOREGROUND
        buildActivity().stop()
        settle()
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        importance = IMPORTANCE_CACHED
        settle()

        assertEquals(2, importanceReads)
        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `an unreadable re-check backgrounds`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = null

        buildActivity().stop()
        settle()

        assertEquals(1, listener.backgroundCount.get())
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `a stale re-check result is discarded after an activity starts and stops`() {
        createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_CACHED
        buildActivity().stop()
        elapseDebounce()
        runWorker()

        buildActivity().start().stop()
        runMain()
        assertEquals(0, listener.backgroundCount.get())

        settle()
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(1, listener.backgroundCount.get())
    }

    @Test
    fun `an activity starting during a re-check discards its result`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_CACHED
        val first = buildActivity()

        first.stop()
        elapseDebounce()
        val second = buildActivity().start()
        first.destroy()
        runWorker()
        runMain()

        assertEquals(0, listener.backgroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        second.stop()
        elapseDebounce()
        runWorker()
        runMain()
        assertEquals(1, listener.backgroundCount.get())
    }

    @Test
    fun `importance is not re-read once a background transition is confirmed`() {
        createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_CACHED
        buildActivity().stop()
        settle()
        assertEquals(1, importanceReads)

        buildActivity().start().stop()
        settle()

        assertEquals(1, importanceReads)
        assertEquals(2, listener.backgroundCount.get())
    }

    @Test
    fun `unbalanced stop callbacks do not corrupt the tracked state`() {
        val tracker = createTracker()
        val controller = buildActivity().start()

        controller.stop()
        controller.stop()
        elapseDebounce()
        assertEquals(1, listener.backgroundCount.get())

        val next = buildActivity().start()
        assertEquals(2, listener.foregroundCount.get())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        next.stop()
        elapseDebounce()
        assertEquals(2, listener.backgroundCount.get())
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
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `closing discards an in-flight re-check`() {
        val tracker = createTracker(IMPORTANCE_FOREGROUND)
        importance = IMPORTANCE_CACHED
        buildActivity().stop()
        elapseDebounce()

        tracker.close()
        runWorker()
        runMain()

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

    private fun createTracker(
        initialImportance: Int? = IMPORTANCE_CACHED,
        registerTracker: Boolean = true,
    ): ActivityProcessLifecycleTracker = ActivityProcessLifecycleTracker(
        eventBus = eventBus,
        initialImportance = initialImportance,
        importanceExecutor = { workerTasks.add(it) },
        readImportance = {
            importanceReads++
            importance
        },
        post = { mainTasks.add(it) },
        postDelayed = { runnable, delayMs -> delayedTasks.add(runnable to delayMs) },
        removeCallbacks = { runnable -> delayedTasks.removeAll { it.first === runnable } },
    ).apply {
        if (registerTracker) {
            register(listener)
        }
    }

    private fun buildActivity(): TestActivityController = TestActivityController(Activity())

    private fun settle() {
        elapseDebounce()
        runWorker()
        runMain()
    }

    private fun elapseDebounce() = elapse(ActivityProcessLifecycleTracker.BACKGROUND_DEBOUNCE_MS)

    private fun elapse(ms: Long) {
        val due = delayedTasks.filter { it.second <= ms }
        delayedTasks.removeAll(due)
        due.forEach { it.first.run() }
    }

    private fun runWorker() = drain(workerTasks)

    private fun runMain() = drain(mainTasks)

    private fun drain(tasks: MutableList<Runnable>) {
        val due = tasks.toList()
        tasks.clear()
        due.forEach(Runnable::run)
    }

    private inner class TestActivityController(private val activity: Activity) {
        fun get(): Activity = activity

        fun start() = apply { eventBus.emit(ActivityLifecycle.STARTED, activity) }

        fun stop() = apply { eventBus.emit(ActivityLifecycle.STOPPED, activity) }

        fun destroy() = apply { eventBus.emit(ActivityLifecycle.DESTROYED, activity) }
    }
}
