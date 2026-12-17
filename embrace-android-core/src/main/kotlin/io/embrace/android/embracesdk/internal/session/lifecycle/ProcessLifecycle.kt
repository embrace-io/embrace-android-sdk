package io.embrace.android.embracesdk.internal.session.lifecycle

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting

/**
 * Holds the process's [ProcessLifecycleMonitor], which has to outlive the SDK instance because it is attached before the SDK starts.
 */
object ProcessLifecycle {

    private var attached: Pair<Application, ProcessLifecycleMonitor>? = null

    /**
     * Starts observing [application]'s activities, unless that has already happened. Call this before any activity is created.
     */
    @Synchronized
    fun attach(application: Application): ProcessLifecycleMonitor {
        attached?.let { (current, monitor) ->
            if (current === application) {
                return monitor
            }
        }
        val monitor = ProcessLifecycleMonitor()
        application.registerActivityLifecycleCallbacks(monitor)
        attached = application to monitor
        return monitor
    }

    /**
     * Returns the monitor for [application]. If nothing attached it earlier, activities may have started unobserved, so this also
     * looks for any that are showing. That is best effort: see [findShowingActivities].
     */
    fun attachAtSdkStart(application: Application, startupContext: Context): ProcessLifecycleMonitor {
        val late = synchronized(this) { attached?.first !== application }
        val monitor = attach(application)
        if (late) {
            val addShowingActivities = {
                runCatching { monitor.addStartedActivities(findShowingActivities(startupContext)) }
                Unit
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                addShowingActivities()
            }
            // an activity's window is only added once onResume() returns, so look again after any callback running now
            Handler(Looper.getMainLooper()).post(addShowingActivities)
        }
        return monitor
    }

    /**
     * Discards the monitor, as happens when the process dies.
     */
    @VisibleForTesting
    @Synchronized
    fun detach() {
        attached?.let { (application, monitor) -> application.unregisterActivityLifecycleCallbacks(monitor) }
        attached = null
    }
}
