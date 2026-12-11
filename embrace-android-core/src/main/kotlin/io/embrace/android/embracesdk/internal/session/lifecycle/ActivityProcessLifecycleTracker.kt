/*
 * Copyright (C) 2018 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.embrace.android.embracesdk.internal.session.lifecycle

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.Process
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.injection.getSystemServiceSafe
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import java.lang.ref.WeakReference
import java.util.concurrent.FutureTask

/**
 * Reports process state transitions by counting started activities, without depending on
 * androidx.lifecycle. This very closely follows the implementation of androidx's ProcessLifecycleOwner (Apache 2.0)
 * https://cs.android.com/androidx/platform/frameworks/support/+/androidx-main:lifecycle/lifecycle-process/src/main/java/androidx/lifecycle/ProcessLifecycleOwner.kt
 *
 * There are a few differences:
 *
 * 1. Tracking begins when the class is constructed, rather than in `InitializationProvider`. We attempt to
 *    address this by setting the initial process state from the process importance ActivityManager reports,
 *    falling back to whether Context is a live activity when the importance can't be read. Reading the importance
 *    is a binder call, so it runs via `submitProbe` and is joined when the state is first needed.
 * 2. The implementation is simplified as several concepts/classes are not relevant to our SDK
 */
class ActivityProcessLifecycleTracker(
    private val eventBus: EventBus,
    startupContext: Context?,
    handler: Handler = Handler(Looper.getMainLooper()),
    private val postDelayed: (Runnable, Long) -> Unit = handler::postDelayed,
    private val removeCallbacks: (Runnable) -> Unit = handler::removeCallbacks,
    private val runningAppProcesses: (Context) -> List<ActivityManager.RunningAppProcessInfo>? = {
        it.getSystemServiceSafe<ActivityManager>(Context.ACTIVITY_SERVICE)?.runningAppProcesses
    },
    submitProbe: (Runnable) -> Unit = Runnable::run,
) : LifecycleTracker {

    private val lock = Any()

    /**
     * The identity hash codes of the activities whose start we have observed and whose stop we have not. The hash code stands in
     * for the activity's identity, so an activity whose stop is never reported isn't held.
     */
    private val startedActivities = mutableSetOf<Int>()

    /**
     * A weakly held reference to an activity taken to be already started when this class was constructed, which absorbs the one
     * unmatched stop that will eventually be reported for it.
     */
    private var unobservedStartedActivity: WeakReference<Activity>? = null

    @Volatile
    private var foreground = false

    @Volatile
    private var listener: ProcessStateListener? = null

    private val backgroundRunnable = Runnable {
        val transitioned = synchronized(lock) {
            val shouldTransition = foreground && startedActivityCount() == 0
            if (shouldTransition) {
                foreground = false
            }
            shouldTransition
        }
        if (transitioned) {
            listener?.onBackground()
        }
    }

    @Volatile
    private var initialStateResolved = false

    private val liveStartupActivity: WeakReference<Activity>? = startupContext.findLiveActivity()?.let(::WeakReference)

    private val foregroundProbe = FutureTask { startupContext.isForegroundProcess() }

    init {
        runCatching { submitProbe(foregroundProbe) }
    }

    override fun getProcessState(): ProcessState {
        resolveInitialState()
        return when {
            foreground -> ProcessState.Foreground
            else -> ProcessState.Background
        }
    }

    private val onStarted = EventHandler<Activity> { activity ->
        removeCallbacks(backgroundRunnable)

        val transitioned = synchronized(lock) {
            startedActivities.add(System.identityHashCode(activity))
            val reserved = unobservedStartedActivity
            if (reserved === UNKNOWN_ACTIVITY || reserved?.get() === activity) {
                unobservedStartedActivity = null
            }
            val wasBackground = !foreground
            foreground = true
            wasBackground
        }
        if (transitioned) {
            listener?.onForeground()
        }
    }

    private val onStopped = EventHandler<Activity> { activity ->
        val debounce = synchronized(lock) {
            if (!startedActivities.remove(System.identityHashCode(activity))) {
                unobservedStartedActivity = null
            }
            foreground && startedActivityCount() == 0
        }
        if (debounce) {
            postDelayed(backgroundRunnable, BACKGROUND_DEBOUNCE_MS)
        }
    }

    private val onDestroyed = EventHandler<Activity> { activity ->
        val debounce = synchronized(lock) {
            val released = unobservedStartedActivity?.get() === activity
            if (released) {
                unobservedStartedActivity = null
            }
            released && foreground && startedActivityCount() == 0
        }
        if (debounce) {
            postDelayed(backgroundRunnable, BACKGROUND_DEBOUNCE_MS)
        }
    }

    override fun register(listener: ProcessStateListener) {
        resolveInitialState()
        this.listener = listener
        eventBus.addHandler(ActivityLifecycle.STARTED, PROCESS_STATE_ORDER, onStarted)
        eventBus.addHandler(ActivityLifecycle.STOPPED, PROCESS_STATE_ORDER, onStopped)
        eventBus.addHandler(ActivityLifecycle.DESTROYED, PROCESS_STATE_ORDER, onDestroyed)

        // androidx replays the current state to a newly added observer, so report the transition
        // that was missed by registering late.
        if (foreground) {
            listener.onForeground()
        }
    }

    override fun close() {
        listener = null
        eventBus.removeHandler(ActivityLifecycle.STARTED, onStarted)
        eventBus.removeHandler(ActivityLifecycle.STOPPED, onStopped)
        eventBus.removeHandler(ActivityLifecycle.DESTROYED, onDestroyed)
        runCatching { removeCallbacks(backgroundRunnable) }
        synchronized(lock) {
            initialStateResolved = true
            startedActivities.clear()
            unobservedStartedActivity = null
        }
    }

    private fun resolveInitialState() {
        if (initialStateResolved) {
            return
        }
        foregroundProbe.run()
        val importanceForeground = runCatching { foregroundProbe.get() }.getOrNull()
        synchronized(lock) {
            if (initialStateResolved) {
                return
            }
            // Only track an activity as a startup activity if the process is in the foreground
            val liveActivity = liveStartupActivity?.get()
            val foregroundProcess = importanceForeground ?: (liveActivity != null)
            foreground = foregroundProcess
            unobservedStartedActivity = when {
                !foregroundProcess -> null
                liveActivity != null -> WeakReference(liveActivity)
                else -> UNKNOWN_ACTIVITY
            }
            initialStateResolved = true
        }
    }

    private fun startedActivityCount(): Int =
        startedActivities.size +
            if (unobservedStartedActivity != null) {
                1
            } else {
                0
            }

    /**
     * Walks the [ContextWrapper] chain looking for an activity that has neither finished nor been
     * destroyed. The SDK is frequently started from an activity, which is a strong signal that the
     * process is already in the foreground.
     */
    private fun Context?.findLiveActivity(): Activity? {
        var ctx = this
        while (ctx is ContextWrapper) {
            if (ctx is Activity) {
                return ctx.takeUnless { it.isFinishing || it.isDestroyed }
            }
            ctx = ctx.baseContext
        }
        return null
    }

    /**
     * Whether the process importance is IMPORTANCE_FOREGROUND, or null if it can't be read. A process running a foreground service
     * is not showing any UI, so only IMPORTANCE_FOREGROUND counts.
     */
    private fun Context?.isForegroundProcess(): Boolean? = runCatching {
        val pid = Process.myPid()
        val process = this?.let(runningAppProcesses)?.firstOrNull { it.pid == pid }
        process?.let { it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
    }.getOrNull()

    internal companion object {

        /**
         * Matches the TIMEOUT_MS value used by androidx's ProcessLifecycleOwner.
         */
        const val BACKGROUND_DEBOUNCE_MS = 700L

        /**
         * Orders these handlers before every default-order one, so that foreground is reported before any other handler runs.
         */
        private const val PROCESS_STATE_ORDER = EventBus.DEFAULT_ORDER - 1

        /**
         * Stub used when the process is in the foreground but the activity cannot be found.
         */
        private val UNKNOWN_ACTIVITY = WeakReference<Activity>(null)
    }
}
