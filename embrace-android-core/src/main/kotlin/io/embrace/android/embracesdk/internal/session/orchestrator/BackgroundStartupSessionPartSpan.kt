package io.embrace.android.embracesdk.internal.session.orchestrator

import android.app.Activity
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityCreated
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import java.util.Collections
import java.util.WeakHashMap

/**
 * With background capture off, keeps the session part span recording since SDK start from carrying into the first foreground
 * part of a process started in the background. The span is dropped once the background-startup window has elapsed and no
 * activity created since the process started is alive. The launch's first activity is created before the process enters the
 * foreground, so a new span is made ready then for what the launch starts, such as the startup trace. Activity events stop
 * mattering once the process enters the foreground. Until then no session part has started, so spans that end are not linked
 * to the session part span.
 */
internal class BackgroundStartupSessionPartSpan(
    private val currentSessionPartSpan: CurrentSessionPartSpan,
    private val configService: ConfigService,
    private val processStateTracker: ProcessStateTracker,
) {
    private val lock = Any()
    private val createdActivities: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())
    private var windowElapsed = false
    private var foregroundEntered = false
    private var eventBus: EventBus? = null

    private val onPreCreated = EventHandler<Activity> { onActivityCreated(it) }
    private val onCreated = EventHandler<ActivityCreated> { onActivityCreated(it.activity) }
    private val onDestroyed = EventHandler<Activity> { onActivityDestroyed(it) }
    private val onStarted = EventHandler<Activity> { onForeground() }

    fun attach(eventBus: EventBus) {
        // a process started in the foreground has no background startup to resolve
        if (configService.config.backgroundActivity.captureEnabled || processStateTracker.getAppState() == ProcessState.Foreground) {
            return
        }
        this.eventBus = eventBus
        currentSessionPartSpan.pauseSpanLinks()
        eventBus.addHandler(ActivityLifecycle.PRE_CREATED, ACTIVITY_EVENT_ORDER, onPreCreated)
        eventBus.addHandler(ActivityLifecycle.CREATED, ACTIVITY_EVENT_ORDER, onCreated)
        eventBus.addHandler(ActivityLifecycle.DESTROYED, ACTIVITY_EVENT_ORDER, onDestroyed)
        eventBus.addHandler(ActivityLifecycle.STARTED, ACTIVITY_EVENT_ORDER, onStarted)
    }

    fun onBackgroundStartupWindowElapsed() {
        synchronized(lock) {
            windowElapsed = true
            dropIfNoLaunch()
        }
    }

    private fun onActivityCreated(activity: Activity) {
        synchronized(lock) {
            if (foregroundEntered) {
                return
            }
            if (createdActivities.isEmpty()) {
                currentSessionPartSpan.readySession()
            }
            createdActivities.add(activity)
        }
    }

    private fun onActivityDestroyed(activity: Activity) {
        synchronized(lock) {
            if (createdActivities.remove(activity)) {
                dropIfNoLaunch()
            }
        }
    }

    /**
     * Stops tracking activities: the process has entered the foreground, whether or not an activity's start was seen.
     */
    fun onForeground() {
        synchronized(lock) {
            foregroundEntered = true
            createdActivities.clear()
        }
        eventBus?.run {
            removeHandler(ActivityLifecycle.PRE_CREATED, onPreCreated)
            removeHandler(ActivityLifecycle.CREATED, onCreated)
            removeHandler(ActivityLifecycle.DESTROYED, onDestroyed)
            removeHandler(ActivityLifecycle.STARTED, onStarted)
        }
    }

    /**
     * A session part has started on the session part span, so spans that end from now on are linked to it.
     */
    fun onSessionPartStarted() {
        if (eventBus != null) {
            currentSessionPartSpan.resumeSpanLinks()
        }
    }

    private fun dropIfNoLaunch() {
        if (configService.config.backgroundActivity.captureEnabled || foregroundEntered) {
            return
        }
        if (windowElapsed && createdActivities.isEmpty()) {
            currentSessionPartSpan.discardSession()
        }
    }

    private companion object {
        // ahead of the startup tracker, which starts the startup trace when the first activity is created
        const val ACTIVITY_EVENT_ORDER = EventBus.DEFAULT_ORDER - 1
    }
}
