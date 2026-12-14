package io.embrace.android.embracesdk.testframework.actions

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot.Companion.sendApplyNotifications
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.Embrace
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.HasBackStack
import io.embrace.android.embracesdk.fakes.HasNavController
import io.embrace.android.embracesdk.fakes.TestNavHostFragmentActivity
import io.embrace.android.embracesdk.api.SdkApi
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.arch.datasource.DataSource
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.capture.connectivity.toOptimisticStatus
import io.embrace.android.embracesdk.internal.instance.SdkState
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/**
 * Interface for performing actions on the [Embrace] instance under test
 */
internal class EmbraceActionInterface(
    private val setup: EmbraceSetupInterface,
    private val instrumentationRegistrySupplier: () -> InstrumentationRegistry,
    private val eventBusSupplier: () -> EventBus,
    private val embraceSupplier: () -> SdkApi,
    private val sdkStateSupplier: () -> SdkState,
    private val startConfig: SdkConfig.() -> Unit,
) {

    /**
     * The [Embrace] instance that can be used for testing
     */
    val embrace: SdkApi by lazy { embraceSupplier() }

    /**
     * The [EventBus] of the SDK under test.
     */
    val eventBus: EventBus
        get() = eventBusSupplier()

    /**
     * The current lifecycle state of the SDK under test.
     */
    val sdkState: SdkState
        get() = sdkStateSupplier()

    val clock: FakeClock
        get() = setup.getClock()

    /**
     * Starts the SDK, for tests that start it themselves, with [config] followed by the config the test rule starts it with.
     */
    fun startSdk(context: Context = ApplicationProvider.getApplicationContext(), config: SdkConfig.() -> Unit = {}) {
        embrace.start(context) {
            config()
            startConfig()
        }
    }

    /**
     * Waits for the user session events raised so far to be delivered to listeners.
     */
    fun awaitUserSessionEvents() = setup.awaitUserSessionEvents()

    private var appHasStarted: Boolean = false

    /** Activities stopped by [stopActivity], which must restart rather than start. */
    private val stoppedActivities = mutableSetOf<ActivityController<*>>()

    /**
     * Starts & ends a session for the purposes of testing. An action can be supplied as a lambda
     * parameter: any code inside the lambda will be executed, so can be used to add breadcrumbs,
     * send log messages etc, while the session is active. The end session message is returned so
     * that the caller can perform further assertions if needed.
     *
     * This function fakes the lifecycle events that trigger a session start & end. The session
     * should always be 30s long. Additionally, it performs assertions against fields that
     * are guaranteed not to change in the start/end message.
     */
    internal fun recordSession(
        isBackgroundActivityEnabled: Boolean = true,
        endInBackground: Boolean = true,
        activityClass: Class<out Activity> = Activity::class.java,
        action: EmbraceActionInterface.() -> Unit = {},
    ): SessionPartTimestamps {
        val sessionAction: () -> Unit = {
            // perform a custom action during the session boundary, e.g. adding a breadcrumb.
            this.action()
            // end session 30s later by entering background
            setup.getClock().tick(30000)
        }
        val activityAndAction = listOf(Robolectric.buildActivity(activityClass) to sessionAction)

        return if (!appHasStarted) {
            appHasStarted = true
            simulateOpeningActivities(
                addStartupActivity = false,
                startInBackground = true,
                endInBackground = endInBackground,
                activitiesAndActions = activityAndAction
            ).let { executionTimestamps ->
                SessionPartTimestamps(
                    startTimeMs = if (isBackgroundActivityEnabled) {
                        executionTimestamps.firstForegroundTimeMs
                    } else {
                        executionTimestamps.executionStartTimeMs
                    },
                    foregroundTimeMs = executionTimestamps.firstForegroundTimeMs,
                    actionTimeMs = executionTimestamps.firstActionTimeMs,
                    endTimeMs = executionTimestamps.lastBackgroundTimeMs
                )
            }
        } else {
            simulateOpeningActivities(
                addStartupActivity = false,
                startInBackground = true,
                endInBackground = endInBackground,
                activitiesAndActions = activityAndAction
            ).let { executionTimestamps ->
                SessionPartTimestamps(
                    startTimeMs = executionTimestamps.firstForegroundTimeMs,
                    foregroundTimeMs = executionTimestamps.firstForegroundTimeMs,
                    actionTimeMs = executionTimestamps.firstActionTimeMs,
                    endTimeMs = executionTimestamps.lastBackgroundTimeMs
                )
            }
        }
    }

    /**
     * Foregrounds the androidx tracker. The activity tracker foregrounds when an activity starts.
     */
    private fun onForeground() {
        if (setup.lifecycleTrackerMode == LifecycleTrackerMode.ANDROIDX) {
            invokeWithMainLooperUnblock {
                setup.fakeLifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
            }
        }
    }

    /**
     * Backgrounds the androidx tracker, or lets the activity tracker's debounce elapse after the last activity stopped.
     */
    private fun onBackground() {
        when (setup.lifecycleTrackerMode) {
            LifecycleTrackerMode.ACTIVITY -> setup.runBackgroundDebounce()
            LifecycleTrackerMode.ANDROIDX -> invokeWithMainLooperUnblock {
                setup.fakeLifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
        }
    }

    fun simulateConnectivityChange(status: ConnectivityStatus) {
        setup.fakeNetworkConnectivityService.connectivityStatus = status
    }

    fun simulateConnectionTypeChange(connectionType: ConnectionType, legacyBehavior: Boolean = false) {
        if (legacyBehavior) {
            simulateConnectivityChange(connectionType.toOptimisticStatus())
        } else {
            when (connectionType) {
                ConnectionType.Wifi -> {
                    simulateConnectivityChange(ConnectivityStatus.Wifi(false))
                    clock.tick(CONNECTIVITY_VALIDATION_GAP)
                    simulateConnectivityChange(ConnectivityStatus.Wifi(true))
                }

                ConnectionType.Wan -> {
                    simulateConnectivityChange(ConnectivityStatus.Wan(false))
                    clock.tick(CONNECTIVITY_VALIDATION_GAP)
                    simulateConnectivityChange(ConnectivityStatus.Wan(true))
                }

                ConnectionType.Unknown -> {
                    simulateConnectivityChange(ConnectivityStatus.Unknown(false))
                    clock.tick(CONNECTIVITY_VALIDATION_GAP)
                    simulateConnectivityChange(ConnectivityStatus.Unknown(true))
                }

                ConnectionType.None -> {
                    simulateConnectivityChange(ConnectivityStatus.None)
                }
            }
        }
    }

    fun simulateOpeningActivities(
        addStartupActivity: Boolean = true,
        startInBackground: Boolean = false,
        endInBackground: Boolean = true,
        createFirstActivity: Boolean = true,
        invokeManualEnd: Boolean = false,
        postOnResume: (Activity) -> Unit = {},
        activitiesAndActions: List<Pair<ActivityController<*>, () -> Unit>> = listOf(
            Robolectric.buildActivity(Activity::class.java) to {},
        ),
    ): AppExecutionTimestamps {
        val appExecutionTimes = AppExecutionTimestamps(executionStartTimeMs = clock.now())
        var lastActivity: ActivityController<*>? = if (addStartupActivity) {
            Robolectric.buildActivity(Activity::class.java)
        } else {
            null
        }?.apply {
            invokeWithMainLooperUnblock(::create)
            invokeWithMainLooperUnblock(::start)
            appExecutionTimes.firstForegroundTimeMs = clock.now()
            onForeground()
            invokeWithMainLooperUnblock(::resume)
            invokeWithMainLooperUnblock(::pause)

            if (startInBackground) {
                invokeWithMainLooperUnblock(::stop)
                appExecutionTimes.lastBackgroundTimeMs = clock.now()
                onBackground()
                setup.getClock().tick(STARTUP_BACKGROUND_TIME)
            } else {
                setup.getClock().tick(ACTIVITY_GAP)
            }
        }
        activitiesAndActions.forEachIndexed { index, (activityController, action) ->
            if (index != 0 || createFirstActivity) {
                invokeWithMainLooperUnblock(activityController::create)
                setup.getClock().tick(LIFECYCLE_EVENT_GAP)
            }
            if (index == 0 && startInBackground) {
                if (appExecutionTimes.firstForegroundTimeMs == 0L) {
                    appExecutionTimes.firstForegroundTimeMs = clock.now()
                }
                onForeground()
            }
            if (stoppedActivities.remove(activityController)) {
                invokeWithMainLooperUnblock(activityController::restart)
            } else {
                invokeWithMainLooperUnblock(activityController::start)
            }
            setup.getClock().tick(LIFECYCLE_EVENT_GAP)
            invokeWithMainLooperUnblock(activityController::resume)
            invokeWithMainLooperUnblock { postOnResume(activityController.get()) }
            setup.getClock().tick(LIFECYCLE_EVENT_GAP)

            if (invokeManualEnd) {
                embrace.addLoadTraceAttribute(activityController.get(), "manual-end", "true")
                val startTime = clock.now()
                setup.getClock().tick(LIFECYCLE_EVENT_GAP)
                val endTime = clock.now()
                embrace.addLoadTraceChildSpan(
                    activity = activityController.get(),
                    name = "loading-time",
                    startTimeMs = startTime,
                    endTimeMs = endTime
                )
                embrace.activityLoaded(activityController.get())
            }

            invokeWithMainLooperUnblock {
                lastActivity?.let(::stopActivity)
            }

            appExecutionTimes.firstActionTimeMs = clock.now()
            action()

            setup.getClock().tick(POST_ACTIVITY_ACTION_DWELL)
            invokeWithMainLooperUnblock(activityController::pause)
            setup.getClock().tick(ACTIVITY_GAP)
            lastActivity = activityController
        }

        if (endInBackground) {
            setup.getClock().tick()
            appExecutionTimes.lastBackgroundTimeMs = clock.now()
            invokeWithMainLooperUnblock {
                lastActivity?.let(::stopActivity)
            }
            onBackground()
        }

        return appExecutionTimes
    }

    /**
     * Simulates opening a [TestNavHostFragmentActivity] and navigating through the given routes.
     * No explicit NavController tracking will be done by the test.
     */
    inline fun <reified T> simulateNavControllerActivityNavigation(
        routes: List<String>,
        activityController: ActivityController<T> = Robolectric.buildActivity(T::class.java),
    ) where T : Activity, T : HasNavController = simulateNavControllerNavigation(routes, activityController)

    /**
     * Simulates opening the given [Activity] and navigating through the given destinations using the NavController provided
     * by the [HasNavController] interface. The public API for tracking NavControllers will be called after onResume
     * to register the given NavController for navigation tracking.
     */
    inline fun <reified T> simulateNavControllerTrackingAndNavigation(
        routes: List<String>,
        activityController: ActivityController<T>,
    ): AppExecutionTimestamps where T : Activity, T : HasNavController =
        simulateNavControllerNavigation(routes, activityController) { activity ->
            embrace.observeNavigation(activity, activityController.get().getNavController())
        }

    inline fun <reified T> simulateBackStackNavigation(
        routes: List<Any>,
        activityController: ActivityController<T> = Robolectric.buildActivity(T::class.java),
    ): AppExecutionTimestamps where T : Activity, T : HasBackStack =
        simulateOpeningActivities(
            addStartupActivity = false,
            startInBackground = true,
            activitiesAndActions = listOf(
                activityController to {
                    activityController.visible()
                    sendApplyNotifications()
                    routes.forEach { route ->
                        clock.tick(POST_ACTIVITY_ACTION_DWELL)
                        activityController.get().getBackStack().add(route)
                        sendApplyNotifications()
                    }
                },
            )
        )

    fun simulateJvmUncaughtException(exc: Throwable) {
        Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(Thread.currentThread(), exc)
    }

    /**
     * Retrieves a data source for use in testing. Generally this function should be discouraged and should only be used when it's
     * non-trivial to invoke the platform API - e.g. when network connectivity changes.
     */
    inline fun <reified T : DataSource> findDataSource(): T {
        val registry = (instrumentationRegistrySupplier() as FakeInstrumentationRegistry)
        return checkNotNull(registry.findByType(T::class))
    }

    inline fun <reified T> simulateNavControllerNavigation(
        routes: List<String>,
        activityController: ActivityController<T>,
        crossinline postResume: (Activity) -> Unit = {},
    ): AppExecutionTimestamps where T : Activity, T : HasNavController =
        simulateOpeningActivities(
            addStartupActivity = false,
            startInBackground = true,
            postOnResume = { activity -> postResume(activity) },
            activitiesAndActions = listOf(
                activityController to {
                    activityController.visible()
                    routes.forEach { route ->
                        clock.tick(POST_ACTIVITY_ACTION_DWELL)
                        activityController.get().getNavController().navigate(route)
                    }
                },
            )
        )

    private fun stopActivity(activityController: ActivityController<*>) {
        activityController.stop()
        stoppedActivities.add(activityController)
    }

    private fun invokeWithMainLooperUnblock(action: () -> Unit) {
        action()
        if (setup.unblockMainLooperOnNavigation) {
            setup.shadowMainLooper.idle()
        }
    }

    companion object {
        const val LIFECYCLE_EVENT_GAP: Long = 10L
        const val CONNECTIVITY_VALIDATION_GAP: Long = 50L
        const val ACTIVITY_GAP: Long = 100L
        const val STARTUP_BACKGROUND_TIME: Long = 1000L
        const val POST_ACTIVITY_ACTION_DWELL: Long = 10000L
    }
}
