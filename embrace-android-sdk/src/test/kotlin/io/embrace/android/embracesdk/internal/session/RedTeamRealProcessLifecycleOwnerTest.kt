package io.embrace.android.embracesdk.internal.session

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.session.lifecycle.LifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.createLifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityLifecycleRelay
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.time.Duration

/**
 * F7, F8 and F10 against a real androidx ProcessLifecycleOwner (initialized by androidx.startup under Robolectric, fed by real
 * Activity lifecycle callbacks from ActivityController, with androidx's 700 ms delay run by the main looper's clock) through
 * the default tracker the SDK's factory builds at the end commit (ActivityProcessLifecycleTracker, fed by the activity lifecycle relay).
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamRealProcessLifecycleOwnerTest {

    private val application: Application = RuntimeEnvironment.getApplication()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val mainLooper = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<ActivityController<out Activity>>()
    private val listener = CountingListener()
    private lateinit var tracker: LifecycleTracker
    private var relay: ActivityLifecycleRelay? = null

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        elapse(2_000)
        runCatching { tracker.close() }
        relay?.close()
    }

    @Test
    fun `control a started and resumed activity is foreground, and background some time after it stops`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        createDefaultTracker()
        val activity = launch()
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        activity.pause().stop()
        elapse(2_000)
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `F7 a foreground process whose launching activity finishes in onCreate returns to the background`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        createDefaultTracker()
        val trampoline = Robolectric.buildActivity(FinishingActivity::class.java).create()
        controllers.add(trampoline)
        trampoline.destroy()
        elapse(2_000)
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `F7 a foreground process in which no activity ever starts has a way back to the background`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        createDefaultTracker()
        elapse(2_000)
        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    @Test
    fun `F8 closing a translucent activity over another one that started before registration stays in the foreground`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val bottom = launch()
        createDefaultTracker()
        val translucent = open(over = bottom)
        close(translucent, revealing = bottom)
        elapse(2_000)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `F8 starting from a translucent activity over another started one stays in the foreground when it closes`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val bottom = launch()
        val translucent = open(over = bottom)
        createDefaultTracker(startupContext = translucent.get())
        close(translucent, revealing = bottom)
        elapse(2_000)
        assertEquals(ProcessState.Foreground, tracker.getProcessState())
        assertEquals(0, listener.backgroundCount.get())
    }

    @Test
    fun `F10 background is reported 700 ms after the last pause, as androidx does, not after the last stop`() {
        setProcessImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        createDefaultTracker()
        val activity = launch()
        assertEquals(ProcessState.Foreground, tracker.getProcessState())

        activity.pause()
        elapse(300)
        activity.stop()
        elapse(400)

        assertEquals(ProcessState.Background, tracker.getProcessState())
    }

    private fun createDefaultTracker(startupContext: Context? = application) {
        val eventBus = EventBus(errorHandler)
        relay = ActivityLifecycleRelay(application, eventBus, errorHandler).also { it.register() }
        tracker = createLifecycleTracker(FakeConfigService(), eventBus, startupContext, errorHandler).also { it.register(listener) }
    }

    private fun launch(): ActivityController<Activity> =
        Robolectric.buildActivity(Activity::class.java).create().start().resume().also { controllers.add(it) }

    /** A translucent activity opening: [over] pauses but stays started. */
    private fun open(over: ActivityController<Activity>): ActivityController<Activity> {
        over.pause()
        return launch()
    }

    /** The translucent activity closing: [revealing] resumes, then it stops and is destroyed. */
    private fun close(translucent: ActivityController<Activity>, revealing: ActivityController<Activity>) {
        translucent.pause()
        revealing.resume()
        translucent.stop().destroy()
    }

    private fun elapse(ms: Long) = mainLooper.idleFor(Duration.ofMillis(ms))

    private fun setProcessImportance(importance: Int) {
        val activityManager = application.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).setProcesses(
            listOf(
                RunningAppProcessInfo().also {
                    it.pid = Process.myPid()
                    it.importance = importance
                },
            ),
        )
    }

    private class FinishingActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            finish()
        }
    }

    private class CountingListener : ProcessStateListener {
        val foregroundCount = java.util.concurrent.atomic.AtomicInteger()
        val backgroundCount = java.util.concurrent.atomic.AtomicInteger()

        override fun onForeground() {
            foregroundCount.incrementAndGet()
        }

        override fun onBackground() {
            backgroundCount.incrementAndGet()
        }
    }
}

