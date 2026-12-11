package io.embrace.android.embracesdk.internal.instrumentation.view

import android.app.Activity
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler

/**
 * Captures an automatic view span for the most recently started activity, through [ViewDataSource]. The span ends
 * when another activity starts or any activity stops.
 *
 * It ends only the spans it started, so views started through the public API are never ended by an activity
 * starting or stopping.
 */
internal class ActivityViewTracker(
    private val eventBus: EventBus,
    private val errorHandler: ErrorHandler,
    private val viewDataSource: ViewDataSource,
) : AutoCloseable {

    private val lock = Any()

    // Names of the views this tracker started and has not yet ended. Normally at most one, since starting an activity
    // ends the previous activity's view, but a view whose end failed stays here so a later event can end it.
    private val openViews: MutableSet<String> = HashSet()

    private val onStarted = EventHandler<Activity> { activity ->
        errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) {
            onActivityStarted(activity.javaClass.name)
        }
    }

    private val onStopped = EventHandler<Activity> {
        errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail, ::onActivityStopped)
    }

    fun subscribe() {
        eventBus.addHandler(ActivityLifecycle.STARTED, onStarted)
        eventBus.addHandler(ActivityLifecycle.STOPPED, onStopped)
    }

    override fun close() {
        eventBus.removeHandler(ActivityLifecycle.STARTED, onStarted)
        eventBus.removeHandler(ActivityLifecycle.STOPPED, onStopped)
    }

    private fun onActivityStarted(name: String) {
        synchronized(lock) {
            // A view of the same name is ended by startView itself, at the new view's start time. If that start fails,
            // the name stays tracked, since the earlier view may still be open.
            endOpenViews(except = name)
            if (viewDataSource.startView(name = name, isManual = false)) {
                openViews.add(name)
            }
        }
    }

    private fun onActivityStopped() {
        synchronized(lock) {
            endOpenViews(except = null)
        }
    }

    private fun endOpenViews(except: String?) {
        openViews.removeAll { name -> name != except && viewDataSource.endView(name = name, isManual = false) }
    }
}
