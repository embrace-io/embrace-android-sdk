package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeProcessStateListener
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.session.lifecycle.ProcessLifecycleMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class ProcessLifecycleMonitorTest {

    private lateinit var listener: FakeProcessStateListener
    private lateinit var pendingTasks: MutableList<Pair<Runnable, Long>>
    private lateinit var monitor: ProcessLifecycleMonitor

    @Before
    fun before() {
        listener = FakeProcessStateListener()
        pendingTasks = mutableListOf()
        monitor = ProcessLifecycleMonitor(
            postDelayed = { runnable, delayMs -> pendingTasks.add(runnable to delayMs) },
            removeCallbacks = { runnable -> pendingTasks.removeAll { it.first === runnable } },
        ).apply { setListener(listener) }
    }

    @Test
    fun `starts in the background`() {
        assertState(ProcessState.Background, foregrounds = 0, backgrounds = 0)
        assertFalse(monitor.activitySeen)
    }

    @Test
    fun `an activity starting and stopping moves between the foreground and the background`() {
        val activity = Activity()
        activity.launch()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)
        assertTrue(monitor.activitySeen)

        activity.leave()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)
        elapseDebounce()
        assertState(ProcessState.Background, foregrounds = 1, backgrounds = 1)
    }

    @Test
    fun `stopping later than the debounce after pausing backgrounds immediately`() {
        val activity = Activity()
        activity.launch()
        monitor.onActivityPaused(activity)
        elapseDebounce()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)

        monitor.onActivityStopped(activity)
        assertState(ProcessState.Background, foregrounds = 1, backgrounds = 1)
    }

    @Test
    fun `a configuration change stays in the foreground`() {
        val activity = Activity()
        activity.launch()
        activity.leave()
        monitor.onActivityDestroyed(activity)
        Activity().launch()
        elapseDebounce()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)
    }

    @Test
    fun `navigating between activities stays in the foreground until the last one stops`() {
        val first = Activity()
        val second = Activity()
        first.launch()
        monitor.onActivityPaused(first)
        second.launch()
        monitor.onActivityStopped(first)
        elapseDebounce()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)

        second.leave()
        elapseDebounce()
        assertState(ProcessState.Background, foregrounds = 1, backgrounds = 1)
    }

    @Test
    fun `a translucent activity closing over another stays in the foreground`() {
        val opaque = Activity()
        val translucent = Activity()
        opaque.launch()
        monitor.onActivityPaused(opaque)
        translucent.launch()
        monitor.onActivityPaused(translucent)
        monitor.onActivityResumed(opaque)
        monitor.onActivityStopped(translucent)
        elapseDebounce()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)
    }

    @Test
    fun `an activity destroyed without starting stays in the background`() {
        val trampoline = Activity()
        monitor.onActivityCreated(trampoline, null)
        monitor.onActivityDestroyed(trampoline)
        assertState(ProcessState.Background, foregrounds = 0, backgrounds = 0)
        assertTrue(monitor.activitySeen)
    }

    @Test
    fun `an activity that started unobserved stopping does not affect others`() {
        Activity().launch()
        Activity().leave()
        elapseDebounce()
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)
    }

    @Test
    fun `state is tracked without a listener`() {
        monitor.setListener(null)
        val activity = Activity()
        activity.launch()
        assertEquals(ProcessState.Foreground, monitor.state)
        activity.leave()
        elapseDebounce()
        assertEquals(ProcessState.Background, monitor.state)
        assertEquals(0, listener.foregroundCount.get())
    }

    @Test
    fun `an activity added after it started keeps the foreground until it stops`() {
        val showing = Activity()
        monitor.addStartedActivities(listOf(showing))
        monitor.addStartedActivities(listOf(showing))
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)

        showing.leave()
        elapseDebounce()
        assertState(ProcessState.Background, foregrounds = 1, backgrounds = 1)
    }

    @Test
    fun `an added activity that had already paused debounces from when it stops`() {
        val paused = Activity()
        monitor.addStartedActivities(listOf(paused))
        monitor.onActivityStopped(paused)
        assertState(ProcessState.Foreground, foregrounds = 1, backgrounds = 0)
        elapseDebounce()
        assertState(ProcessState.Background, foregrounds = 1, backgrounds = 1)
    }

    private fun Activity.launch() {
        monitor.onActivityCreated(this, null)
        monitor.onActivityStarted(this)
        monitor.onActivityResumed(this)
    }

    private fun Activity.leave() {
        monitor.onActivityPaused(this)
        monitor.onActivityStopped(this)
    }

    private fun elapseDebounce() {
        val due = pendingTasks.filter { it.second <= ProcessLifecycleMonitor.BACKGROUND_DEBOUNCE_MS }
        pendingTasks.removeAll(due)
        due.forEach { it.first.run() }
    }

    private fun assertState(state: ProcessState, foregrounds: Int, backgrounds: Int) {
        assertEquals(state, monitor.state)
        assertEquals(foregrounds, listener.foregroundCount.get())
        assertEquals(backgrounds, listener.backgroundCount.get())
    }
}
