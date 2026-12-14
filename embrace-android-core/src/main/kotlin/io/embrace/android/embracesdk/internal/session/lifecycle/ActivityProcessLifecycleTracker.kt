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
import android.os.Handler
import android.os.Looper
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import java.util.concurrent.Executor

/**
 * Reports process state transitions by tracking started activities, without depending on
 * androidx.lifecycle. This very closely follows the implementation of androidx's ProcessLifecycleOwner (Apache 2.0)
 * https://cs.android.com/androidx/platform/frameworks/support/+/androidx-main:lifecycle/lifecycle-process/src/main/java/androidx/lifecycle/ProcessLifecycleOwner.kt
 *
 * There are a few differences:
 *
 * 1. Tracking begins when the class is constructed, rather than in `InitializationProvider`. The initial process state
 *    comes from [initialImportance]. While activities that started before tracking may still be started, a background
 *    transition is only reported once [readImportance], run on [importanceExecutor], confirms no UI is visible. A process
 *    that reports visible UI without any activity, e.g. a bound service or overlay, stays in the foreground.
 * 2. The implementation is simplified as several concepts/classes are not relevant to our SDK
 */
class ActivityProcessLifecycleTracker(
    private val eventBus: EventBus,
    initialImportance: Int?,
    private val importanceExecutor: Executor,
    private val readImportance: () -> Int? = ::readProcessImportance,
    handler: Handler = Handler(Looper.getMainLooper()),
    private val post: (Runnable) -> Unit = { handler.post(it) },
    private val postDelayed: (Runnable, Long) -> Unit = handler::postDelayed,
    private val removeCallbacks: (Runnable) -> Unit = handler::removeCallbacks,
) : LifecycleTracker {

    private val lock = Any()

    /**
     * Identity hash codes of the started activities, so no activity is held.
     */
    private val started = HashSet<Int>()

    /**
     * Whether activities that started before tracking may still be started.
     */
    private var unobserved = isUiVisible(initialImportance)

    /**
     * Bumped on every start and on close, so a stale background check is discarded.
     */
    private var generation = 0

    /**
     * How many more times a re-check that still reports visible UI is retried.
     */
    private var retriesLeft = 0

    @Volatile
    private var foreground = unobserved

    @Volatile
    private var listener: ProcessStateListener? = null

    private val backgroundRunnable = Runnable {
        val (expectedGeneration, verify) = synchronized(lock) { generation to unobserved }
        if (verify) {
            importanceExecutor.execute {
                val visible = isUiVisible(readImportance())
                post { onBackgroundCheck(expectedGeneration, visible) }
            }
        } else {
            onBackgroundCheck(expectedGeneration, false)
        }
    }

    override fun getProcessState(): ProcessState = when {
        foreground -> ProcessState.Foreground
        else -> ProcessState.Background
    }

    private val onStarted = EventHandler<Activity> { activity ->
        removeCallbacks(backgroundRunnable)

        val transitioned = synchronized(lock) {
            started.add(System.identityHashCode(activity))
            generation++
            val wasBackground = !foreground
            foreground = true
            wasBackground
        }
        if (transitioned) {
            listener?.onForeground()
        }
    }

    /**
     * Destroys count too, as an activity destroyed without starting can be the last UI, e.g. a trampoline.
     */
    private val onStoppedOrDestroyed = EventHandler<Activity> { activity ->
        val debounce = synchronized(lock) {
            started.remove(System.identityHashCode(activity))
            awaitsBackground(MAX_VISIBLE_RECHECKS)
        }
        if (debounce) {
            scheduleBackground()
        }
    }

    override fun register(listener: ProcessStateListener) {
        this.listener = listener
        eventBus.addHandler(ActivityLifecycle.STARTED, PROCESS_STATE_ORDER, onStarted)
        eventBus.addHandler(ActivityLifecycle.STOPPED, PROCESS_STATE_ORDER, onStoppedOrDestroyed)
        eventBus.addHandler(ActivityLifecycle.DESTROYED, PROCESS_STATE_ORDER, onStoppedOrDestroyed)

        // androidx replays the current state to a newly added observer, so report the transition
        // that was missed by registering late.
        if (foreground) {
            listener.onForeground()
        }

        // activities may have stopped before the relay was registered, so check once
        if (synchronized(lock) { unobserved && awaitsBackground(0) }) {
            scheduleBackground()
        }
    }

    override fun close() {
        listener = null
        eventBus.removeHandler(ActivityLifecycle.STARTED, onStarted)
        eventBus.removeHandler(ActivityLifecycle.STOPPED, onStoppedOrDestroyed)
        eventBus.removeHandler(ActivityLifecycle.DESTROYED, onStoppedOrDestroyed)
        runCatching { removeCallbacks(backgroundRunnable) }
        synchronized(lock) {
            started.clear()
            unobserved = false
            generation++
        }
    }

    private fun scheduleBackground() {
        removeCallbacks(backgroundRunnable)
        postDelayed(backgroundRunnable, BACKGROUND_DEBOUNCE_MS)
    }

    /**
     * Moves to the background unless an activity has started since the check was scheduled. A [visible] result is
     * retried instead, as the importance can lag the last stop.
     */
    private fun onBackgroundCheck(expectedGeneration: Int, visible: Boolean) {
        val retry = synchronized(lock) {
            when {
                !foreground || started.isNotEmpty() || expectedGeneration != generation -> return
                !visible -> {
                    foreground = false
                    unobserved = false
                    false
                }
                retriesLeft == 0 -> return
                else -> {
                    retriesLeft--
                    true
                }
            }
        }
        if (retry) {
            scheduleBackground()
        } else {
            listener?.onBackground()
        }
    }

    /**
     * Whether a background check is due, allowing [retries] of a visible result. Called under [lock].
     */
    private fun awaitsBackground(retries: Int): Boolean {
        val due = foreground && started.isEmpty()
        if (due) {
            retriesLeft = retries
        }
        return due
    }

    internal companion object {

        /**
         * Matches the TIMEOUT_MS value used by androidx's ProcessLifecycleOwner.
         */
        const val BACKGROUND_DEBOUNCE_MS = 700L

        const val MAX_VISIBLE_RECHECKS = 3

        /**
         * Orders these handlers before every default-order one, so that foreground is reported before any other handler runs.
         */
        private const val PROCESS_STATE_ORDER = EventBus.DEFAULT_ORDER - 1
    }
}
