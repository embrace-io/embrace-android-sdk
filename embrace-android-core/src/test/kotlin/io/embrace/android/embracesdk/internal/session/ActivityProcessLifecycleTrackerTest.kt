package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeProcessStateListener
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.ProcessLifecycleMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class ActivityProcessLifecycleTrackerTest {

    private lateinit var listener: FakeProcessStateListener
    private lateinit var monitor: ProcessLifecycleMonitor
    private lateinit var mainThreadQueue: MutableList<Runnable>
    private lateinit var warnings: MutableList<String>
    private var onMainThread = true

    @Before
    fun before() {
        listener = FakeProcessStateListener()
        monitor = ProcessLifecycleMonitor()
        mainThreadQueue = mutableListOf()
        warnings = mutableListOf()
    }

    @Test
    fun `an activity starting after registration is reported without a warning`() {
        val tracker = createTracker().apply { register(listener) }
        assertEquals(ProcessState.Background, tracker.getProcessState())

        monitor.onActivityStarted(Activity())
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(1, listener.foregroundCount.get())
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `an activity that started before registration is reported with a warning`() {
        monitor.onActivityStarted(Activity())
        val tracker = createTracker()
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        tracker.register(listener)
        assertEquals(1, listener.foregroundCount.get())
        assertEquals(listOf(ActivityProcessLifecycleTracker.LATE_START_WARNING), warnings)
    }

    @Test
    fun `nothing is reported after the tracker closes`() {
        val tracker = createTracker().apply { register(listener) }
        tracker.close()
        monitor.onActivityStarted(Activity())
        assertEquals(0, listener.foregroundCount.get())
    }

    @Test
    fun `registration off the main thread is posted and dropped if the tracker closes first`() {
        onMainThread = false
        monitor.onActivityStarted(Activity())
        val tracker = createTracker().apply { register(listener) }
        assertEquals(0, listener.foregroundCount.get())

        tracker.close()
        mainThreadQueue.forEach(Runnable::run)
        assertEquals(0, listener.foregroundCount.get())
    }

    private fun createTracker() = ActivityProcessLifecycleTracker(
        monitor,
        isMainThread = { onMainThread },
        postToMainThread = { mainThreadQueue.add(it) },
        logWarning = { warnings.add(it) },
    )
}
