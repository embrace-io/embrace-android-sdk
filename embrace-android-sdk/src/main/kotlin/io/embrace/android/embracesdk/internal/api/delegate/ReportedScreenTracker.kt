package io.embrace.android.embracesdk.internal.api.delegate

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal.ScreenChanged
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal.ScreenSourceAttached
import io.embrace.android.embracesdk.internal.arch.navigation.getId
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.utils.event.EventKey
import java.lang.ref.WeakReference

/**
 * Starts and stops the screens a caller outside the SDK reports through the internal interface, as [ScreenSource.Navigation]
 * screens of the Activity they are shown in, and names them in the screen state. It follows the androidx-navigation tracker, so
 * that a navigation screen behaves the same whichever reported it: at most one is open at a time, starting one stops the one
 * open, it stays open while its Activity is paused, and it stops when its Activity is destroyed.
 *
 * Calls arrive on whichever thread the caller makes them, and are posted to the main thread, where the Activity lifecycle is
 * relayed, so the state here is only touched there and needs no synchronization.
 */
internal class ReportedScreenTracker(
    private val clock: Clock,
    private val eventBus: EventBus,
    private val errorHandler: ErrorHandler,
    versionChecker: VersionChecker,
    private val uptimeMs: () -> Long = SystemClock::uptimeMillis,
    private val postToMainThread: (Runnable) -> Unit = { Handler(Looper.getMainLooper()).post(it) },
) {

    /**
     * A screen started in the Activity [activityId]. It is also the screen's tag, so its start and stop carry the same one.
     */
    private class ReportedScreen(val activityId: Int)

    /**
     * A screen reported while no Activity was resumed, started when one next resumes.
     */
    private class PendingScreen(val name: String, val navigationStartUptimeMs: Long?)

    private val resumedKey: EventKey<Activity>
    private val pausedKey: EventKey<Activity>

    init {
        val usePrePostCallbacks = versionChecker.isAtLeast(Build.VERSION_CODES.Q)
        resumedKey = if (usePrePostCallbacks) ActivityLifecycle.PRE_RESUMED else ActivityLifecycle.RESUMED
        pausedKey = if (usePrePostCallbacks) ActivityLifecycle.POST_PAUSED else ActivityLifecycle.PAUSED
    }

    private var resumedActivity: WeakReference<Activity>? = null
    private var openScreen: ReportedScreen? = null
    private var pendingScreen: PendingScreen? = null

    /**
     * The Activities this tracker has named screens in, so that each is told once that a screen source names its screens.
     */
    private val attachedActivities = mutableSetOf<Int>()

    private val onResumed = EventHandler<Activity> { activity ->
        errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) {
            resumedActivity = WeakReference(activity)
            val pending = pendingScreen ?: return@guardSdkCode
            pendingScreen = null
            start(activity.getId(), pending.name, pending.navigationStartUptimeMs)
        }
    }

    private val onPaused = EventHandler<Activity> { activity ->
        errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) {
            if (resumedActivity?.get() === activity) {
                resumedActivity = null
            }
        }
    }

    private val onDestroyed = EventHandler<Activity> { activity ->
        errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) {
            val id = activity.getId()
            attachedActivities.remove(id)
            val open = openScreen
            if (open != null && open.activityId == id) {
                stop(open, clock.now(), ScreenStop.Reason.Hidden)
            }
        }
    }

    fun subscribe() {
        eventBus.addHandler(resumedKey, onResumed)
        eventBus.addHandler(pausedKey, onPaused)
        eventBus.addHandler(ActivityLifecycle.DESTROYED, onDestroyed)
    }

    /**
     * Starts the screen [name] in the resumed Activity, stopping the screen open. [navigationStartEpochMs] is when the navigation
     * to it began, in epoch milliseconds on the SDK's [clock] (what `Embrace.getSdkCurrentTimeMs()` reads) rather than the raw
     * wall clock, or null when the screen was returned to.
     *
     * With no Activity resumed, the screen changes within the Activity of the screen open, as androidx-navigation's would in a
     * paused Activity, or, with none open, starts when an Activity next resumes.
     */
    fun startScreen(name: String, navigationStartEpochMs: Long?) {
        postToMainThread(
            Runnable {
                errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) {
                    val navigationStartUptimeMs = navigationStartEpochMs?.let(::sdkClockToUptimeMs)
                    val activityId = resumedActivity?.get()?.getId() ?: openScreen?.activityId
                    if (activityId == null) {
                        pendingScreen = PendingScreen(name, navigationStartUptimeMs)
                    } else {
                        pendingScreen = null
                        start(activityId, name, navigationStartUptimeMs)
                    }
                }
            },
        )
    }

    /**
     * Stops the screen open, if there is one, and drops a screen waiting for an Activity to resume.
     */
    fun stopScreen() {
        postToMainThread(
            Runnable {
                errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) {
                    pendingScreen = null
                    openScreen?.let { stop(it, clock.now(), ScreenStop.Reason.Navigated) }
                }
            },
        )
    }

    private fun start(activityId: Int, name: String, navigationStartUptimeMs: Long?) {
        val timestampMs = clock.now()
        if (attachedActivities.add(activityId)) {
            eventBus.emit(NavigationSignal.KEY, ScreenSourceAttached(activityId, timestampMs))
        }
        eventBus.emit(NavigationSignal.KEY, ScreenChanged(activityId, name, timestampMs))
        openScreen?.let { stop(it, timestampMs, ScreenStop.Reason.Navigated) }

        val screen = ReportedScreen(activityId)
        openScreen = screen
        eventBus.emit(
            ScreenStart.KEY,
            ScreenStart(
                name = name,
                source = ScreenSource.Navigation,
                screenId = activityId,
                timestampMs = timestampMs,
                screenTag = screen,
                navigationStartUptimeMs = navigationStartUptimeMs,
            ),
        )
    }

    private fun stop(screen: ReportedScreen, timestampMs: Long, reason: ScreenStop.Reason) {
        openScreen = null
        eventBus.emit(
            ScreenStop.KEY,
            ScreenStop(ScreenSource.Navigation, screen.activityId, timestampMs, reason, screenTag = screen),
        )
    }

    private fun sdkClockToUptimeMs(sdkClockMs: Long): Long = uptimeMs() - (clock.now() - sdkClockMs)
}
