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
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener

/**
 * Tracks whether the process is in the foreground from its activities' callbacks. This is a port of androidx's
 * ProcessLifecycleOwner (Apache 2.0), reduced to its ON_START and ON_STOP events:
 * https://cs.android.com/androidx/platform/frameworks/support/+/androidx-main:lifecycle/lifecycle-process/src/main/java/androidx/lifecycle/ProcessLifecycleOwner.kt
 *
 * Like the original, it is exact only if it observes every activity, so [ProcessLifecycle] attaches it before the first is created.
 * It differs in tracking activities by identity rather than counting them, so that the callbacks of an activity that started
 * unobserved can't be mistaken for those of another.
 *
 * The reasons for not using the original, and the costs, are in embrace-android-sdk/STARTUP.md.
 *
 * Every function must be called on the main thread. The properties can be read from any.
 */
class ProcessLifecycleMonitor(
    handler: Handler = Handler(Looper.getMainLooper()),
    private val postDelayed: (Runnable, Long) -> Unit = handler::postDelayed,
    private val removeCallbacks: (Runnable) -> Unit = handler::removeCallbacks,
) : Application.ActivityLifecycleCallbacks {

    // identity hash codes, so that no activity is held
    private val started = mutableSetOf<Int>()
    private val resumed = mutableSetOf<Int>()
    private var pauseSent = true
    private var listener: ProcessStateListener? = null

    @Volatile
    var state: ProcessState = ProcessState.Background
        private set

    /**
     * Whether any activity has been created in this process, as far as this can tell.
     */
    @Volatile
    var activitySeen: Boolean = false
        private set

    private val delayedPauseRunnable = Runnable {
        if (resumed.isEmpty()) {
            pauseSent = true
            dispatchStopIfNeeded()
        }
    }

    /**
     * Reports every subsequent transition to [listener], and the current state if it is the foreground, as androidx does.
     */
    fun setListener(listener: ProcessStateListener?) {
        this.listener = listener
        if (state == ProcessState.Foreground) {
            listener?.onForeground()
        }
    }

    /**
     * Treats [activities] as started, for those that did so before this was attached.
     */
    fun addStartedActivities(activities: List<Activity>) {
        activities.forEach { activity ->
            if (System.identityHashCode(activity) !in started) {
                onActivityStarted(activity)
                onActivityResumed(activity)
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        activitySeen = true
    }

    override fun onActivityStarted(activity: Activity) {
        activitySeen = true
        started.add(System.identityHashCode(activity))
        if (state == ProcessState.Background) {
            state = ProcessState.Foreground
            listener?.onForeground()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        resumed.add(System.identityHashCode(activity))
        pauseSent = false
        removeCallbacks(delayedPauseRunnable)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed.remove(System.identityHashCode(activity)) && resumed.isEmpty()) {
            postDelayed(delayedPauseRunnable, BACKGROUND_DEBOUNCE_MS)
        }
    }

    override fun onActivityStopped(activity: Activity) {
        // only has an effect for an activity that was already paused when it was added by addStartedActivities
        onActivityPaused(activity)
        started.remove(System.identityHashCode(activity))
        dispatchStopIfNeeded()
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        // no-op
    }

    override fun onActivityDestroyed(activity: Activity) {
        // no-op
    }

    private fun dispatchStopIfNeeded() {
        if (started.isEmpty() && pauseSent && state == ProcessState.Foreground) {
            state = ProcessState.Background
            listener?.onBackground()
        }
    }

    companion object {

        /**
         * How long after the last activity pauses the process can be reported as backgrounded. Matches androidx's TIMEOUT_MS.
         */
        const val BACKGROUND_DEBOUNCE_MS: Long = 700L
    }
}
