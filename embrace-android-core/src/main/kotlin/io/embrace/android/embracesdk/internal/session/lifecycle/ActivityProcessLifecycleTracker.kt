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
 * ProcessLifecycleOwner (Apache 2.0), reduced to ON_START and ON_STOP:
 * https://cs.android.com/androidx/platform/frameworks/support/+/androidx-main:lifecycle/lifecycle-process/src/main/java/androidx/lifecycle/ProcessLifecycleOwner.kt
 *
 * There is one per process, which outlives the SDK instance. Like the original, it is attached by androidx.startup, before the first
 * activity is created. Unlike the original, it is also attached when the SDK starts, if it wasn't already. It is therefore right in an
 * app that disables androidx.startup, or in a process other than the main one, as long as the SDK starts in Application.onCreate().
 * ProcessLifecycleOwner reports the background forever in both. If the SDK starts later than that in either, activities that have
 * already started are missed, so this reports the background until the next one starts.
 */
class ActivityProcessLifecycleTracker private constructor() : LifecycleTracker, Application.ActivityLifecycleCallbacks {

    private val handler = Handler(Looper.getMainLooper())

    // Identity hash codes rather than androidx's counts, as an activity that started unobserved would unbalance those
    private val started = mutableSetOf<Int>()
    private val resumed = mutableSetOf<Int>()
    private var pauseSent = true
    private var listener: ProcessStateListener? = null

    @Volatile
    private var state = ProcessState.Background

    @Volatile
    private var closed = false

    private val delayedPauseRunnable = Runnable {
        pauseSent = true
        dispatchStopIfNeeded()
    }

    override fun getProcessState(): ProcessState = state

    override fun register(listener: ProcessStateListener) = runOnMainThread {
        if (!closed) {
            this.listener = listener
            if (state == ProcessState.Foreground) {
                listener.onForeground()
            }
        }
    }

    override fun close() {
        closed = true
        runOnMainThread { listener = null }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

    override fun onActivityStarted(activity: Activity) {
        started.add(System.identityHashCode(activity))
        if (state == ProcessState.Background) {
            state = ProcessState.Foreground
            listener?.onForeground()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        resumed.add(System.identityHashCode(activity))
        pauseSent = false
        handler.removeCallbacks(delayedPauseRunnable)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed.remove(System.identityHashCode(activity)) && resumed.isEmpty()) {
            handler.postDelayed(delayedPauseRunnable, BACKGROUND_DEBOUNCE_MS)
        }
    }

    override fun onActivityStopped(activity: Activity) {
        started.remove(System.identityHashCode(activity))
        dispatchStopIfNeeded()
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    override fun onActivityDestroyed(activity: Activity) {}

    private fun dispatchStopIfNeeded() {
        if (started.isEmpty() && pauseSent && state == ProcessState.Foreground) {
            state = ProcessState.Background
            listener?.onBackground()
        }
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == handler.looper) {
            action()
        } else {
            handler.post(action)
        }
    }

    companion object {
        private const val BACKGROUND_DEBOUNCE_MS = 700L

        private var instance: ActivityProcessLifecycleTracker? = null

        /**
         * Returns the process's tracker, attaching it if needed.
         */
        @Synchronized
        fun attach(application: Application): ActivityProcessLifecycleTracker =
            instance ?: ActivityProcessLifecycleTracker().also {
                instance = it
                application.registerActivityLifecycleCallbacks(it)
            }
    }
}
