// Target path: embrace-android-instrumentation-startup-trace/src/test/kotlin/io/embrace/android/embracesdk/internal/instrumentation/startup/startup/StartupTraceLateStartRedTeamTest.kt
// Run command: ./gradlew :embrace-android-instrumentation-startup-trace:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.instrumentation.startup.startup.StartupTraceLateStartRedTeamTest"
package io.embrace.android.embracesdk.internal.instrumentation.startup.startup

import android.app.Activity
import android.os.Build.VERSION_CODES
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeActivityLifecycleListener
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeDrawEventEmitter
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeProcessInfo
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityCreated
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.startup.StartupClassifierImpl
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.instrumentation.startup.AppStartupTraceEmitter
import io.embrace.android.embracesdk.internal.instrumentation.startup.StartupServiceImpl
import io.embrace.android.embracesdk.internal.instrumentation.startup.StartupTracker
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

// Finding 7 (fails at c9e594e9d):
// When onBackground() runs before firstActivityInit() (e.g., late SDK start after MainActivity.onCreate()),
// AppStartupTraceEmitter consumes recordStartupOnce while appStartupCompleteCallback is null. A subsequent
// activity then opens a warm startup root span that can never complete, and StartupTracker never registers
// activityLoadEventEmitter (permanently disabling UI Load Tracing).
@RunWith(AndroidJUnit4::class)
internal class StartupTraceLateStartRedTeamTest {

    @Test
    fun `backgrounding before first observed activity creation does not leak warm startup span or disable UI load tracing`() {
        val application = RuntimeEnvironment.getApplication()
        val clock = FakeClock()
        val destination = FakeTelemetryDestination()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val startupService = StartupServiceImpl(destination, errorHandler) { 1 }.apply {
            setSdkStartupInfo(
                startTimeMs = clock.now(),
                endTimeMs = clock.now() + 10L,
                endState = ProcessState.Foreground,
                threadName = "main",
            )
        }
        val versionChecker = VersionChecker { minApi -> VERSION_CODES.Q >= minApi }
        val emitter = AppStartupTraceEmitter(
            clock = clock,
            startupServiceProvider = { startupService },
            destination = destination,
            versionChecker = versionChecker,
            errorHandler = errorHandler,
            startupClassifier = StartupClassifierImpl(),
            manualEnd = false,
            processInfo = FakeProcessInfo(fakeStartRequestedTime = null),
        )
        val uiLoadEmitter = FakeActivityLifecycleListener()
        val drawEmitter = FakeDrawEventEmitter()
        val eventBus = EventBus(errorHandler)
        val tracker = StartupTracker(
            appStartupDataCollector = emitter,
            activityLoadEventEmitter = uiLoadEmitter,
            drawEventEmitter = drawEmitter,
            eventBus = eventBus,
            errorHandler = errorHandler,
        )
        tracker.register(application)

        // Late start: first activity was already created before tracker registered, then app backgrounds.
        clock.tick(1000L)
        emitter.onBackground()

        // Later, user returns and a second activity is created, started, resumed, and rendered.
        clock.tick(10_000L)
        val secondActivity = Robolectric.buildActivity(Activity::class.java).get()
        eventBus.emit(ActivityLifecycle.PRE_CREATED, secondActivity)
        eventBus.emit(ActivityLifecycle.CREATED, ActivityCreated(secondActivity, null))
        eventBus.emit(ActivityLifecycle.STARTED, secondActivity)
        eventBus.emit(ActivityLifecycle.RESUMED, secondActivity)
        drawEmitter.draw(secondActivity)

        // No warm startup span should be left unended, and UI load emitter must be registered.
        val openStartupSpans = destination.createdSpans.filter {
            it.name == AppStartupTraceEmitter.WARM_APP_STARTUP_ROOT_SPAN && it.isRecording()
        }
        assertTrue("Warm startup span leaked unended", openStartupSpans.isEmpty())
        val createdBefore = uiLoadEmitter.onCreateInvokedCount
        Robolectric.buildActivity(Activity::class.java).create()
        assertTrue(
            "activityLoadEventEmitter should be registered once startup finishes",
            uiLoadEmitter.onCreateInvokedCount > createdBefore,
        )
    }
}
