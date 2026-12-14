// Target path: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/FocalMomentRedTeamTest.kt
// Run command: ./gradlew :embrace-android-instrumentation-vitals:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.vitals.FocalMomentRedTeamTest"
package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.VitalsConfig
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTrackerImpl
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadRelay
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadResult
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadTracker
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessCapture
import io.embrace.android.embracesdk.internal.vitals.smoothness.SmoothnessResult
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(AndroidJUnit4::class)
internal class FocalMomentRedTeamTest {

    // Finding 1: On API 26+, FrameMetrics.VSYNC_TIMESTAMP is frame START (same timebase as INTENDED_VSYNC_TIMESTAMP),
    // not completion. Subtracting TOTAL_DURATION pushes frameDispatchNanos backward by TOTAL_DURATION, causing
    // VitalsCollector to split back-to-back janky frames into separate 1-second groups and drop smoothness reports.
    // Fails at c9e594e9d.
    @Test
    fun `Finding 1 Api26FrameMetricsStrategy should not split two consecutive janky frames within one second into separate groups`() {
        val errorHandler = FakeErrorHandler()
        val eventBus = EventBus(errorHandler)
        val scheduler = FakeVitalsScheduler()
        val clock = FakeClock()
        val tracker = FocalMomentTrackerImpl(scheduler, clock, eventBus).apply { subscribe() }
        val collector = VitalsCollector(eventBus).apply { subscribe() }
        val results = mutableListOf<SmoothnessResult>()
        val smoothness = SmoothnessCapture(
            eventBus = eventBus,
            emit = results::add,
            collector = collector,
            reportDroppedFramesPerSecond = 10,
            tracker = tracker,
        ).apply { subscribe() }

        val strategy = FrameMetricsStrategy.create(
            refreshIntervalNanos = 16_666_666L,
            jankHeuristicMultiplier = 2.0,
            versionChecker = VersionChecker { min -> Build.VERSION_CODES.S >= min },
        )
        val frameListener = VitalsFrameMetricsListener(
            arrayOf(tracker, collector, smoothness),
            strategy,
            OnceUiCallbackErrorTracker(errorHandler),
        )

        // Open a focal moment at uptime 10_000ms
        ShadowSystemClock.advanceBy(Duration.ofMillis(10_000))
        val down = MotionEvent.obtain(10_000L, 10_000L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, down)
        down.recycle()

        // Frame 1: real API 26+ FrameMetrics for a 150ms janky frame starting at 10_000ms (jank ~117ms = ~7 ref frames)
        // INTENDED_VSYNC_TIMESTAMP = 10_000ms, VSYNC_TIMESTAMP = 10_000ms, TOTAL_DURATION = 150ms -> finishes at 10_150ms.
        // Frame 2: starts 900ms after Frame 1's start (10_900ms) -> still within 1 second of Frame 1's start!
        // Takes 150ms (jank ~117ms = ~7 ref frames). Combined group jank = ~14 ref frames >= threshold 10!
        // Because Api26FrameMetricsStrategy sets frameDispatchNanos = 10_000 - 150 = 9_850ms,
        // Frame 2 computes vsyncNanos - groupStart = 10_900 - 9_850 = 1_050ms >= 1_000ms and SPLITS THE GROUP!
        fun deliverRealApi26Frame(startMs: Long, durationMs: Long) {
            val fm = mockk<FrameMetrics> {
                every { getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) } returns startMs * 1_000_000L
                every { getMetric(FrameMetrics.VSYNC_TIMESTAMP) } returns startMs * 1_000_000L
                every { getMetric(FrameMetrics.TOTAL_DURATION) } returns durationMs * 1_000_000L
                every { getMetric(FrameMetrics.FIRST_DRAW_FRAME) } returns 0L
            }
            frameListener.onFrameMetricsAvailable(mockk<Window>(), fm, 0)
        }

        deliverRealApi26Frame(startMs = 10_000L, durationMs = 150L)
        deliverRealApi26Frame(startMs = 10_900L, durationMs = 150L)
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 11_100L, ScreenStop.Reason.Hidden, null))

        assertEquals(
            "Consecutive janky frames 900ms apart (total ~14 dropped ref frames) should cross threshold 10 and emit a SmoothnessResult",
            1,
            results.size,
        )
        assertTrue("Expected worstGroupDroppedFrames >= 10, got ${results.single().worstGroupDroppedFrames}", results.single().worstGroupDroppedFrames >= 10)
    }

    // Finding 4: A focal moment that already settled is missing from its screen's screen_stop totals (and lost between Activities)
    // Fails at c9e594e9d.
    @Test
    fun `Finding 4 already settled focal moment should be counted on its screen's screen_stop event`() {
        val application: Application = ApplicationProvider.getApplicationContext()
        val errorHandler = FakeErrorHandler()
        val args = FakeInstrumentationArgs(application, errorHandler = errorHandler)
        args.configService.config = EmbraceConfig(
            autoDataCapture = { AutoDataCaptureConfig(smoothnessCaptureEnabled = { true }) },
        )
        val dataSource = VitalsDataSource(args)
        dataSource.onDataCaptureEnabled()

        val activity = buildActivity(Activity::class.java).setup().get()
        args.eventBus.emit(ActivityLifecycle.RESUMED, activity)
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("A", ScreenSource.Activity, 1, 0L, screenTag = activity))

        val down = MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        val up = MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 0f, 0f, 0)
        activity.window.callback.dispatchTouchEvent(down)
        activity.window.callback.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()

        // Let the moment settle (State.Settled) with NO extra artificial frame afterward
        val vitalsLooper = shadowOf(checkNotNull(dataSource.vitalsScheduler).handler.looper)
        val mainLooper = shadowOf(Looper.getMainLooper())
        vitalsLooper.idle()
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        vitalsLooper.idle()
        mainLooper.idle()
        vitalsLooper.idle()

        // Now user leaves Activity A -> ScreenStop runs synchronously on main thread before MSG_SCREEN_CHANGE runs on Vitals thread
        val stopA = ScreenStop(ScreenSource.Activity, 1, 300L, ScreenStop.Reason.Hidden, screenTag = activity)
        args.eventBus.emit(ScreenStop.KEY, stopA)
        vitalsLooper.idle() // MSG_SCREEN_CHANGE now flushes the settled moment in the gap before Activity B starts

        // Activity B starts later
        val activityB = Any()
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("B", ScreenSource.Activity, 2, 350L, screenTag = activityB))
        val stopB = ScreenStop(ScreenSource.Activity, 2, 400L, ScreenStop.Reason.Hidden, screenTag = activityB)
        args.eventBus.emit(ScreenStop.KEY, stopB)

        dataSource.onDataCaptureDisabled()

        assertEquals(
            "Activity A's settled focal moment was omitted from Activity A's screen_stop (and also absent from B: ${stopB.writtenAttributes()})",
            "1",
            stopA.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_SETTLED_FOCAL_MOMENTS],
        )
    }

    // C12-F4 & F5: multi-touch ACTION_POINTER_DOWN/UP keeps held threshold; ACTION_CANCEL drops back to idle threshold
    @Test
    fun `C12 F4 F5 ACTION_CANCEL releases touchHeld and settles at tight idle threshold`() {
        val eventBus = EventBus(FakeErrorHandler())
        val scheduler = FakeVitalsScheduler()
        val tracker = FocalMomentTrackerImpl(scheduler, FakeClock(), eventBus, idleThresholdMs = 100L, heldIdleThresholdMs = 500L)
        tracker.subscribe()

        val ends = mutableListOf<FocalMomentEnd>()
        eventBus.addHandler(FocalMomentEnd.KEY) { ends.add(it) }

        val t0 = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        val cancel = MotionEvent.obtain(t0, t0 + 10, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, down)
        eventBus.emit(TOUCH_EVENTS, cancel)
        down.recycle()
        cancel.recycle()

        ShadowSystemClock.advanceBy(Duration.ofMillis(120))
        scheduler.runDue()
        shadowOf(Looper.getMainLooper()).idle()
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 200L, ScreenStop.Reason.Hidden, null))

        assertEquals(FocalOutcome.Settled, ends.single().outcome)
    }

    // C12-F20: markForReport() called while FocalMomentEnd is being delivered is ignored
    @Test
    fun `C12 F20 markForReport during FocalMomentEnd delivery does not mark the ended or next moment`() {
        val eventBus = EventBus(FakeErrorHandler())
        val scheduler = FakeVitalsScheduler()
        val tracker = FocalMomentTrackerImpl(scheduler, FakeClock(), eventBus).apply { subscribe() }
        val ends = mutableListOf<FocalMomentEnd>()
        eventBus.addHandler(FocalMomentEnd.KEY) { end ->
            ends.add(end)
            tracker.markForReport()
        }

        val down = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, down)
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 20L, ScreenStop.Reason.Hidden, null))
        eventBus.emit(TOUCH_EVENTS, down)
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 30L, ScreenStop.Reason.Hidden, null))
        down.recycle()

        assertEquals(listOf(false, false), ends.map { it.reported })
    }

    // C12-F27: negative smoothnessTimeoutMs produces negative duration FocalMomentEnd (fails contract of non-negative duration)
    @Test
    fun `C12 F27 negative smoothnessTimeoutMs should not emit negative focal moment duration`() {
        val eventBus = EventBus(FakeErrorHandler())
        val scheduler = FakeVitalsScheduler()
        val tracker = FocalMomentTrackerImpl(scheduler, FakeClock(), eventBus, timeoutMs = -100L).apply { subscribe() }
        val ends = mutableListOf<FocalMomentEnd>()
        eventBus.addHandler(FocalMomentEnd.KEY) { ends.add(it) }

        ShadowSystemClock.advanceBy(Duration.ofMillis(1000))
        val down = MotionEvent.obtain(1000L, 1000L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, down)
        down.recycle()
        tracker.onFrame(vsyncNanos = 1_016_000_000L, frameDispatchNanos = 1_000_000_000L, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 1)

        val end = ends.single()
        assertTrue(
            "FocalMomentEnd has negative duration: start=${end.startUptimeNanos} end=${end.endUptimeNanos}",
            end.endUptimeNanos >= end.startUptimeNanos,
        )
    }

    // C12-F33: responsiveness enabled while smoothness is off creates no vitals data source
    @Test
    fun `C12 F33 interaction responsiveness enabled without smoothness creates no data source`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext<Application>())
        args.configService.config = EmbraceConfig(
            autoDataCapture = {
                AutoDataCaptureConfig(
                    screenCaptureEnabled = { true },
                    smoothnessCaptureEnabled = { false },
                    interactionResponsivenessCaptureEnabled = { true },
                )
            },
        )
        assertNull(checkNotNull(VitalsInstrumentationProvider().register(args)).invoke())
    }

    // C12-F41 & F45: ScreenLoadRelay ignores ACTION_CANCEL and interrupts on onAppBackgrounded
    @Test
    fun `C12 F41 F45 ScreenLoadRelay ignores ACTION_CANCEL and abandons load on background`() {
        val eventBus = EventBus(FakeErrorHandler())
        val scheduler = FakeVitalsScheduler()
        val results = mutableListOf<ScreenLoadResult>()
        val relay = ScreenLoadRelay(
            scheduler = scheduler,
            eventBus = eventBus,
            tracker = ScreenLoadTracker(scheduler, FakeClock(), results::add, idleThresholdMs = 100L),
        ).apply { subscribe() }

        val t0 = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, cancel)
        cancel.recycle()
        relay.onNavigationStart("Dest", t0 + 50)
        relay.onNavigationEnd("Dest", t0 + 60)
        // Background interrupts before settle
        relay.onAppBackgrounded()
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        scheduler.runDue()

        assertTrue("Backgrounded screen load must be discarded", results.isEmpty())
        relay.close()
    }

    // C12-F39: SmoothnessCapture.close() frees open moment stamps
    @Test
    fun `C12 F39 SmoothnessCapture close frees open focal moment stamps`() {
        val eventBus = EventBus(FakeErrorHandler())
        val scheduler = FakeVitalsScheduler()
        val tracker = FocalMomentTrackerImpl(scheduler, FakeClock(), eventBus).apply { subscribe() }
        val collector = VitalsCollector(eventBus).apply { subscribe() }
        val smoothness = SmoothnessCapture(eventBus, {}, collector, 10, tracker).apply { subscribe() }

        val down = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        eventBus.emit(TOUCH_EVENTS, down)
        down.recycle()
        val otherStamp = collector.stuckRunMs.stamp()
        collector.onFrame(100_000_000L, 0L, 100_000_000L, 100_000_000L, 7)

        smoothness.close()

        val sixMore = List(6) { collector.stuckRunMs.stamp() }
        assertEquals(100, collector.stuckRunMs.takeMax(otherStamp))
        sixMore.forEach { collector.stuckRunMs.takeMax(it) }
    }

    // Finding 10b: VitalsActivityListener fails to install frame listener if window.callback is null
    @Test
    fun `Finding 10b null window callback should not prevent frame metrics listener installation`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val eventBus = EventBus(errorHandler)
        val navListener = object : NavigationListener {}
        val activityListener = VitalsActivityListener(
            navigationListener = navListener,
            frameListeners = emptyArray(),
            navSource = ActivityNavigationSource(navListener),
            frameMetricsHandler = android.os.Handler(Looper.getMainLooper()),
            frameMetricsStrategy = FrameMetricsStrategy.create(16_666_666L),
            eventBus = eventBus,
            errorHandler = errorHandler,
            versionChecker = VersionChecker { true },
        ).apply { subscribe() }

        val activity = buildActivity(Activity::class.java).setup().get()
        activity.window.callback = null
        eventBus.emit(ActivityLifecycle.RESUMED, activity)

        assertTrue("Null window.callback should be tolerated without tracking UiCallbackFail", errorHandler.sdkErrorMessages.isEmpty())
        activityListener.close()
    }
}
