// Target path: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/ScreenTrackingRedTeamTest.kt
// Run command: ./gradlew :embrace-android-instrumentation-vitals:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.vitals.ScreenTrackingRedTeamTest"
package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.semconv.EmbScreenAttributes.EMB_SCREEN_ID
import io.embrace.android.embracesdk.semconv.EmbScreenAttributes.EMB_SCREEN_NAME
import io.embrace.android.embracesdk.semconv.EmbScreenAttributes.EMB_SCREEN_STOP_REASON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity

@RunWith(AndroidJUnit4::class)
internal class ScreenTrackingRedTeamTest {

    private var partId: String? = "part-1"
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var args: FakeInstrumentationArgs
    private lateinit var dataSource: ScreenDataSource

    @Before
    fun setUp() {
        partId = "part-1"
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        args = FakeInstrumentationArgs(
            errorHandler = errorHandler,
            sessionPartIdSupplier = { partId },
            versionChecker = VersionChecker { min -> Build.VERSION_CODES.Q >= min },
        )
        dataSource = ScreenDataSource(args)
        dataSource.onDataCaptureEnabled()
    }

    // C10-S1: empty and long screen names are recorded without crashing
    @Test
    fun `C10 S1 empty and over-limit screen names are recorded on screen_start`() {
        val longName = "a".repeat(3000)
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("", ScreenSource.Activity, 1, 10L, screenTag = null))
        args.eventBus.emit(ScreenStart.KEY, ScreenStart(longName, ScreenSource.Activity, 2, 20L, screenTag = null))

        val events = args.destination.createdSpans.single().events
        assertEquals("", events[0].attributes[EMB_SCREEN_NAME])
        assertEquals(longName, events[1].attributes[EMB_SCREEN_NAME])
    }

    // C10-S3 & S4 & S25: double resume and unpaired stop (late SDK start)
    @Test
    fun `C10 S3 S4 S25 unpaired stop and doubled starts are recorded without throwing`() {
        val activity = buildActivity(Activity::class.java).get()
        // Late start: pause arrives with no prior resume
        args.eventBus.emit(ActivityLifecycle.POST_PAUSED, activity)
        // Double resume without pause
        args.eventBus.emit(ActivityLifecycle.PRE_RESUMED, activity)
        args.eventBus.emit(ActivityLifecycle.PRE_RESUMED, activity)
        args.eventBus.emit(ActivityLifecycle.POST_PAUSED, activity)

        val names = args.destination.createdSpans.single().events.map { it.name }
        assertEquals(listOf("screen_stop", "screen_start", "screen_start", "screen_stop"), names)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    // C10-S6: startSpanCapture failure is caught and tracked via errorHandler
    @Test
    fun `C10 S6 throwing startSpanCapture is guarded and later events do not crash`() {
        val baseArgs = FakeInstrumentationArgs(
            errorHandler = errorHandler,
            sessionPartIdSupplier = { "part-1" },
        )
        val failingDest = object : TelemetryDestination by baseArgs.destination {
            override fun startSpanCapture(
                name: String,
                startTimeMs: Long,
                parent: SpanToken?,
                type: EmbType,
                private: Boolean,
            ): SpanToken {
                throw IllegalStateException("span start failed")
            }
        }
        val failingArgs = object : InstrumentationArgs by baseArgs {
            override val destination: TelemetryDestination = failingDest
        }
        val ds = ScreenDataSource(failingArgs)
        ds.onDataCaptureEnabled()
        baseArgs.eventBus.emit(ScreenStart.KEY, ScreenStart("A", ScreenSource.Activity, 1, 10L, screenTag = null))

        assertTrue(errorHandler.sdkErrorMessages.any { it.msg == SdkErrorType.DataSourceDataCaptureFail.toString() })
    }

    // C10-S8: throwing stop handler after writing partial attributes still allows recorder to run
    @Test
    fun `C10 S8 stop handler throwing after writing an attribute does not prevent recording`() {
        args.eventBus.addHandler(ScreenStop.KEY) { stop ->
            stop.setAttribute("partial", "1")
            throw RuntimeException("handler boom")
        }
        args.eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 20L, ScreenStop.Reason.Hidden, screenTag = null))

        val event = args.destination.createdSpans.single().events.single()
        assertEquals("1", event.attributes["partial"])
        assertEquals("activity-1", event.attributes[EMB_SCREEN_ID])
        assertEquals("hidden", event.attributes[EMB_SCREEN_STOP_REASON])
        assertTrue(errorHandler.sdkErrorMessages.any { it.msg == SdkErrorType.EventBusHandlerFail.toString() })
    }

    // C10-S13 / Finding 9: screen event arriving between onPreSessionEnd and onPostSessionChange is dropped
    // Contract: every screen start and stop while active should be recorded on the emb-screen span.
    // Fails at c9e594e9d because span is null in the gap between onPreSessionEnd and onPostSessionChange.
    @Test
    fun `C10 S13 screen start and stop between onPreSessionEnd and onPostSessionChange should not be silently dropped`() {
        args.sessionEndListeners.forEach { it.onPreSessionEnd() }
        // Simulate main-thread navigation occurring while a background session transition builds the ending payload
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("DuringTransition", ScreenSource.Activity, 7, 100L, screenTag = null))
        args.sessionChangeListeners.forEach { it.onPostSessionChange() }

        val allEvents = args.destination.createdSpans.flatMap { it.events }
        assertTrue(
            "ScreenStart emitted during session-part boundary gap was silently dropped",
            allEvents.any { it.name == "screen_start" && it.attributes[EMB_SCREEN_NAME] == "DuringTransition" },
        )
    }

    // C10-S15 & S16: config change (recreation) and multi-window multi-resume produce distinct paired ids
    @Test
    fun `C10 S15 S16 multi-window concurrent resumes and recreation produce distinct screen ids`() {
        val first = buildActivity(Activity::class.java).get()
        val second = buildActivity(Activity::class.java).get()

        // Multi-resume: both resume before either pauses
        args.eventBus.emit(ActivityLifecycle.PRE_RESUMED, first)
        args.eventBus.emit(ActivityLifecycle.PRE_RESUMED, second)
        args.eventBus.emit(ActivityLifecycle.POST_PAUSED, first)
        args.eventBus.emit(ActivityLifecycle.POST_PAUSED, second)

        val events = args.destination.createdSpans.single().events
        assertEquals(4, events.size)
        assertEquals(events[0].attributes[EMB_SCREEN_ID], events[2].attributes[EMB_SCREEN_ID])
        assertEquals(events[1].attributes[EMB_SCREEN_ID], events[3].attributes[EMB_SCREEN_ID])
        assertTrue(events[0].attributes[EMB_SCREEN_ID] != events[1].attributes[EMB_SCREEN_ID])
    }

    // C10-S19: a handler registered at Int.MAX_VALUE after the recorder runs after onStop reads attributes
    @Test
    fun `C10 S19 handler registered at MAX_VALUE after recorder misses the recorded stop event`() {
        args.eventBus.addHandler(ScreenStop.KEY, Int.MAX_VALUE) { it.setAttribute("too_late", "yes") }
        args.eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 20L, ScreenStop.Reason.Hidden, screenTag = null))

        val stopEvent = args.destination.createdSpans.single().events.single()
        assertEquals(null, stopEvent.attributes["too_late"])
    }

    // C10-S20: more than 20 attributes written on ScreenStop keep id and reason first in insertion order
    @Test
    fun `C10 S20 id and stop_reason remain the first two keys when over 20 attributes are written`() {
        args.eventBus.addHandler(ScreenStop.KEY) { stop ->
            for (i in 1..25) {
                stop.setAttribute("attr_$i", "val_$i")
            }
        }
        args.eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 20L, ScreenStop.Reason.Hidden, screenTag = null))

        val keys = args.destination.createdSpans.single().events.single().attributes.keys.toList()
        assertEquals(EMB_SCREEN_ID, keys[0])
        assertEquals(EMB_SCREEN_STOP_REASON, keys[1])
        assertEquals(27, keys.size)
    }

    // C10-S27: re-enabling ScreenDataSource after disable resumes recording without duplicate spans
    @Test
    fun `C10 S27 re-enabling after disable records on a fresh span without duplicating events`() {
        dataSource.onDataCaptureDisabled()
        dataSource.onDataCaptureEnabled()

        args.eventBus.emit(ScreenStart.KEY, ScreenStart("AfterReenable", ScreenSource.Activity, 1, 50L, screenTag = null))

        assertEquals(2, args.destination.createdSpans.size)
        assertEquals(1, args.destination.createdSpans.last().events.size)
    }
}
