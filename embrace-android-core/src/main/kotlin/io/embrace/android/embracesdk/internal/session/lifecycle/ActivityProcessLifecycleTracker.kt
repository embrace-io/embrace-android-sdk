package io.embrace.android.embracesdk.internal.session.lifecycle

import android.os.Handler
import android.os.Looper
import android.util.Log
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener

/**
 * Reports process state transitions as observed by a [ProcessLifecycleMonitor], without depending on androidx.lifecycle.
 */
class ActivityProcessLifecycleTracker(
    private val monitor: ProcessLifecycleMonitor,
    private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
    private val postToMainThread: (Runnable) -> Unit = { Handler(Looper.getMainLooper()).post(it) },
    private val logWarning: (String) -> Unit = { Log.w("Embrace", it) },
) : LifecycleTracker {

    @Volatile
    private var closed = false

    override fun getProcessState(): ProcessState = monitor.state

    override fun register(listener: ProcessStateListener) {
        runOnMainThread {
            // close() may have been called before a posted registration ran
            if (!closed) {
                if (monitor.activitySeen) {
                    logWarning(LATE_START_WARNING)
                }
                monitor.setListener(listener)
            }
        }
    }

    override fun close() {
        closed = true
        runOnMainThread { monitor.setListener(null) }
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (isMainThread()) {
            action()
        } else {
            postToMainThread(Runnable(action))
        }
    }

    internal companion object {
        const val LATE_START_WARNING =
            "The Embrace SDK was started after an activity was created, so telemetry from before then, such as crashes and the " +
                "app startup trace, is missing. Start it automatically or in Application.onCreate() instead."
    }
}
