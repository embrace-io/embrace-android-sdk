package io.embrace.android.embracesdk.internal.vitals

import android.app.Activity
import android.app.Application
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.FrameMetrics
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityCreated
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.VitalsConfig
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.semconv.EmbFocalMomentAttributes
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import io.embrace.android.embracesdk.semconv.EmbVitalsConfigAttributes
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.FrameMetricsBuilder
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(AndroidJUnit4::class)
internal class VitalsDataSourceTest {

    private val telemetryService = FakeInternalTelemetryService()
    private val mainLooper = shadowOf(Looper.getMainLooper())

    private fun createDataSource(
        spanLimit: Int,
        responsivenessEnabled: Boolean = false,
        displayManager: DisplayManager? = null,
        eventBus: EventBus? = null,
        vitalsConfig: VitalsConfig = VitalsConfig(spanLimit = { spanLimit }),
    ): Pair<VitalsDataSource, FakeInstrumentationArgs> {
        val application: Application = ApplicationProvider.getApplicationContext()
        val errorHandler = FakeErrorHandler()
        val args = FakeInstrumentationArgs(
            application,
            errorHandler = errorHandler,
            eventBus = eventBus ?: EventBus(errorHandler),
            telemetryService = telemetryService,
            systemServiceSupplier = { name -> if (name == Context.DISPLAY_SERVICE) displayManager else null },
        )
        application.registerActivityLifecycleCallbacks(BusRelay(args.eventBus))
        args.configService.config = EmbraceConfig(
            autoDataCapture = { AutoDataCaptureConfig(interactionResponsivenessCaptureEnabled = { responsivenessEnabled }) },
            vitals = { vitalsConfig },
        )
        return VitalsDataSource(args) to args
    }

    /**
     * Emits [count] spans through the data source's limit strategy — the same path the focal moment and
     * screen-load spans take.
     */
    private fun VitalsDataSource.emit(count: Int) {
        repeat(count) {
            captureTelemetry {
                recordCompletedSpan(name = "vitals-test-span", startTimeMs = 0L, endTimeMs = 1L)
            }
        }
    }

    @Test
    fun `spans are emitted up to the configured limit and then dropped`() {
        val (dataSource, args) = createDataSource(spanLimit = 3)

        dataSource.emit(5)

        assertEquals(3, args.destination.completedSpans().size)
    }

    @Test
    fun `the limit is shared across both vitals span types`() {
        val (dataSource, args) = createDataSource(spanLimit = 250)

        dataSource.emit(400)

        assertEquals(250, args.destination.completedSpans().size)
    }

    @Test
    fun `the limit resets on a session part change`() {
        val (dataSource, args) = createDataSource(spanLimit = 3)
        dataSource.emit(5)

        dataSource.resetDataCaptureLimits()
        dataSource.emit(5)

        assertEquals(6, args.destination.completedSpans().size)
    }

    @Test
    fun `a dropped span is tracked as an applied limit`() {
        val (dataSource, args) = createDataSource(spanLimit = 1)

        dataSource.emit(3)

        assertEquals(1, args.destination.completedSpans().size)
        assertEquals(
            List(2) { "vitals_data_source" to AppliedLimitType.Drop },
            telemetryService.appliedLimits,
        )
    }

    @Test
    fun `a foreground session part records its frame counts when it ends`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext())
        val dataSource = VitalsDataSource(args)
        dataSource.countFrames(dropped = true, expectedFrames = 7) // before the part started
        dataSource.onPostSessionChange()
        dataSource.countFrames(dropped = false, expectedFrames = 1)
        dataSource.countFrames(dropped = true, expectedFrames = 3)

        dataSource.onPreSessionEnd()

        assertEquals(2L, args.destination.attributes[EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES])
        assertEquals(4L, args.destination.attributes[EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
    }

    @Test
    fun `each foreground session part carries the report thresholds from its start`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext())
        args.configService.config = EmbraceConfig(
            autoDataCapture = { AutoDataCaptureConfig(interactionResponsivenessCaptureEnabled = { true }) },
            vitals = { VitalsConfig(smoothnessReportDroppedFramesPerSecond = { 20 }) },
        )
        val dataSource = VitalsDataSource(args)
        val thresholds = EmbVitalsConfigAttributes.VITALS_REPORT_THRESHOLDS to
            "smoothness_report_dropped_frames_per_second=20,interaction_responsiveness_report_ms=200"

        dataSource.onPostSessionChange()
        assertEquals(
            "written as the part starts, the configured value and the default",
            listOf(thresholds),
            args.destination.sessionPartAttributeWrites,
        )

        dataSource.onPreSessionEnd()
        dataSource.onPostSessionChange()
        assertEquals("and again on the next part", thresholds, args.destination.sessionPartAttributeWrites.last())
    }

    @Test
    fun `the report thresholds leave out interaction responsiveness when it isn't captured`() {
        assertEquals(
            "smoothness_report_dropped_frames_per_second=10",
            SessionPartVitalsWriter.reportThresholds(VitalsConfig(), responsivenessEnabled = false),
        )
    }

    @Test
    fun `a background session part records no frame counts, and does not carry them into the next part`() {
        val processStateTracker = FakeProcessStateTracker(ProcessState.Background)
        val args =
            FakeInstrumentationArgs(ApplicationProvider.getApplicationContext(), processStateTracker = processStateTracker)
        val dataSource = VitalsDataSource(args)
        dataSource.onPostSessionChange()
        dataSource.countFrames(dropped = true, expectedFrames = 2)

        dataSource.onPreSessionEnd()
        assertTrue(args.destination.sessionPartAttributeWrites.isEmpty())

        // the app foregrounds: the next part counts only its own frames
        processStateTracker.state = ProcessState.Foreground
        dataSource.onPostSessionChange()
        dataSource.countFrames(dropped = false, expectedFrames = 1)
        dataSource.onPreSessionEnd()

        assertEquals(0L, args.destination.attributes[EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES])
        assertEquals(1L, args.destination.attributes[EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
    }

    @Test
    fun `the screen being left is given the frame counts since the previous screen was left`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext())
        val dataSource = VitalsDataSource(args)
        dataSource.onDataCaptureEnabled()
        dataSource.countFrames(dropped = true, expectedFrames = 5)

        assertEquals(screenFrameAttributes(dropped = 4, expected = 5), args.collectScreenAttributes())
        assertEquals(screenFrameAttributes(dropped = 0, expected = 0), args.collectScreenAttributes())
    }

    @Test
    fun `screen and session part counts overlap without interfering`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext())
        val dataSource = VitalsDataSource(args)
        dataSource.onDataCaptureEnabled()

        dataSource.countFrames(dropped = true, expectedFrames = 3)
        assertEquals(screenFrameAttributes(dropped = 2, expected = 3), args.collectScreenAttributes())
        dataSource.countFrames(dropped = false, expectedFrames = 1)
        assertEquals(screenFrameAttributes(dropped = 0, expected = 1), args.collectScreenAttributes())
        dataSource.countFrames(dropped = false, expectedFrames = 1)
        dataSource.onPreSessionEnd()

        // the session part spans all three screens' frames, however often the screen counts were read
        assertEquals(2L, args.destination.attributes[EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES])
        assertEquals(5L, args.destination.attributes[EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
    }

    @Test
    fun `enabling data capture registers one screen attributes source`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext())
        assertEquals(0, args.navigationTrackingService.screenAttributesSources.size)

        VitalsDataSource(args).onDataCaptureEnabled()

        assertEquals(1, args.navigationTrackingService.screenAttributesSources.size)
    }

    @Test
    fun `at API 31+ frames are budgeted and counted against the display's live refresh rate, in the screen counts and the collector`() {
        val display = mockk<Display> { every { refreshRate } returns 60f }
        val listener = slot<DisplayManager.DisplayListener>()
        val displayManager = mockk<DisplayManager>(relaxed = true) {
            every { getDisplay(Display.DEFAULT_DISPLAY) } returns display
            every { registerDisplayListener(capture(listener), any()) } just Runs
        }
        val (dataSource, args) = createDataSource(spanLimit = 10, displayManager = displayManager)
        val activity = dataSource.startScreen()
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)

        // 30ms is within the 2x budget at 60Hz; at 120Hz it's past it, and spans 4 refresh intervals
        activity.get().renderFrame(durationMs = 30)
        dataSource.idleVitalsThread()
        assertEquals(screenFrameAttributes(dropped = 0, expected = 1), args.collectScreenAttributes())
        val afterOnTimeFrame = dataSource.vitalsCollector.snapshotTotalsOnly()
        assertEquals(1L, afterOnTimeFrame.counts.expectedFrames)
        assertEquals(0L, afterOnTimeFrame.counts.droppedFrames)

        every { display.refreshRate } returns 120f
        listener.captured.onDisplayChanged(Display.DEFAULT_DISPLAY)
        activity.get().renderFrame(durationMs = 30)
        dataSource.idleVitalsThread()
        assertEquals(screenFrameAttributes(dropped = 3, expected = 4), args.collectScreenAttributes())
        val droppedFrame = dataSource.vitalsCollector.totalsSince(afterOnTimeFrame)
        assertEquals(4L, droppedFrame.counts.expectedFrames)
        assertEquals(3L, droppedFrame.counts.droppedFrames)
        assertTrue(droppedFrame.counts.jankNanos > 0L)

        dataSource.onDataCaptureDisabled()
        verify { displayManager.unregisterDisplayListener(listener.captured) }
    }

    @Test
    fun `window callbacks are installed when data capture is enabled`() {
        val (dataSource, _) = createDataSource(spanLimit = 1)
        dataSource.onDataCaptureEnabled()
        val activity = buildActivity(Activity::class.java).setup().get()

        assertTrue(activity.window.callback is VitalsWindowCallback)
        dataSource.onDataCaptureDisabled()
    }

    @Test
    fun `activity events are not handled after data capture is disabled`() {
        val (dataSource, _) = createDataSource(spanLimit = 1)
        dataSource.onDataCaptureEnabled()
        dataSource.onDataCaptureDisabled()
        val activity = buildActivity(Activity::class.java).setup().get()
        assertFalse(activity.window.callback is VitalsWindowCallback)
    }

    @Test
    fun `a janky tap records one focal moment span, and a frame after its settle isn't counted in it`() {
        val (dataSource, args) = createDataSource(spanLimit = 10)
        val activity = dataSource.startScreen()

        activity.get().touch(MotionEvent.ACTION_DOWN)
        activity.get().touch(MotionEvent.ACTION_UP)
        dataSource.idleVitalsThread() // the focal moment opens
        // janky enough to mark the moment for report
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos() + 16.ms, totalNanos = JANKY_FRAME_NANOS)

        // quiet past the idle threshold: once a responsive main thread answers the check, the moment settles, its end held back in
        // case a late frame continues it
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        dataSource.idleVitalsThread()
        mainLooper.idle()
        dataSource.idleVitalsThread()
        assertTrue(args.destination.completedSpans().isEmpty())

        // a frame after the idle gap ends the settled moment before the collector counts it, so it isn't in the moment
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos())

        // the only span recorded, carrying the moment's vitals
        val moment = args.destination.completedSpans().single()
        assertEquals("focal-moment", moment.name)
        assertEquals(EmbType.Performance.FocalMoment, moment.type)
        assertTrue(moment.private)
        assertEquals("interaction", moment.attributes[EmbFocalMomentAttributes.FOCAL_MOMENT_TYPE])
        assertEquals("settled", moment.attributes[EmbFocalMomentAttributes.FOCAL_MOMENT_OUTCOME])
        assertEquals("13", moment.attributes[EmbFocalMomentAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES])
        assertTrue(moment.attributes.containsKey(EmbFocalMomentAttributes.SMOOTHNESS_NORMALIZED_DROPPED_FRAMES))
        val expected = checkNotNull(moment.attributes[EmbFocalMomentAttributes.SMOOTHNESS_EXPECTED_FRAMES]).toLong()
        val dropped = checkNotNull(moment.attributes[EmbFocalMomentAttributes.SMOOTHNESS_DROPPED_FRAMES]).toLong()
        assertEquals("one frame rendered in it: the janky one", 1L, expected - dropped)
        dataSource.onDataCaptureDisabled()
    }

    @Test
    fun `a blocked touch records one focal moment span with its block and dispatch delay, from the touch-down`() {
        val (dataSource, args) = createDataSource(spanLimit = 10, responsivenessEnabled = true)
        val activity = dataSource.startScreen()
        val starts = mutableListOf<FocalMomentStart>()
        args.eventBus.addHandler(FocalMomentStart.KEY, EventHandler<FocalMomentStart> { starts.add(it) })
        val ends = mutableListOf<FocalMomentEnd>()
        args.eventBus.addHandler(FocalMomentEnd.KEY, EventHandler<FocalMomentEnd> { ends.add(it) })

        val downTime = SystemClock.uptimeMillis()
        ShadowSystemClock.advanceBy(Duration.ofMillis(30)) // dispatched 30ms after it occurred
        activity.get().touch(MotionEvent.ACTION_DOWN, downTime)
        activity.get().touch(MotionEvent.ACTION_UP)
        dataSource.idleVitalsThread() // the focal moment opens and starts the probe
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos()) // on time, so only the block marks it

        // a 250ms block, 100ms into which the quiet moment's settle comes due on the Vitals thread
        Handler(Looper.getMainLooper()).post {
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            dataSource.idleVitalsThread()
            ShadowSystemClock.advanceBy(Duration.ofMillis(150))
        }
        mainLooper.idle()
        dataSource.idleVitalsThread() // the block is reported, and the late main-thread check keeps the moment open
        dataSource.stopScreen(activity, args.eventBus)

        // the only span recorded, though both captures were on
        val moment = args.destination.completedSpans().single()
        assertEquals("focal-moment", moment.name)
        assertTrue(moment.private)
        assertEquals("interrupted", moment.attributes[EmbFocalMomentAttributes.FOCAL_MOMENT_OUTCOME])
        assertEquals("30", moment.attributes[EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS])
        assertEquals("1", moment.attributes[EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT])
        // late by the block less the probe's pace
        assertEquals("234", moment.attributes[EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS])
        assertEquals("234", moment.attributes[EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS])
        // its frame was on time, so it has no jank, worst group or stuck run
        assertFalse(moment.attributes.containsKey(EmbFocalMomentAttributes.SMOOTHNESS_DROPPED_FRAMES))
        assertFalse(moment.attributes.containsKey(EmbFocalMomentAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES))
        assertFalse(moment.attributes.containsKey(EmbFocalMomentAttributes.SMOOTHNESS_LONGEST_STUCK_MS))
        // it starts at the touch-down's OS event, 30ms before the moment opened, and ends with the moment
        val start = starts.single()
        val openedMs = start.openedUptimeNanos / 1_000_000L
        assertEquals(downTime, start.inputEventUptimeMs)
        assertEquals(start.openedEpochMs - (openedMs - downTime), moment.startTimeMs)
        val end = ends.single()
        assertEquals("ends with the moment", end.startEpochMs + (end.endUptimeNanos - end.startUptimeNanos) / 1_000_000L, moment.endTimeMs)
    }

    @Test
    fun `a screen's stop carries the totals of its clean and bad moments`() {
        val (dataSource, args) = createDataSource(spanLimit = 10, responsivenessEnabled = true)
        val activity = dataSource.startScreen()
        val screenId = activity.get().hashCode()
        args.eventBus.emit(ScreenStart.KEY, ScreenStart("main", ScreenSource.Activity, screenId, 0L, screenTag = activity.get()))

        // a clean tap, with an on-time frame, settles with a responsive main thread
        activity.get().touch(MotionEvent.ACTION_DOWN)
        activity.get().touch(MotionEvent.ACTION_UP)
        dataSource.idleVitalsThread()
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos())
        mainLooper.idleFor(Duration.ofMillis(200))
        dataSource.answerSettleCheck()

        // a tap dispatched slowly enough to report ends the settled moment and opens the next, which a block runs through
        activity.get().touch(MotionEvent.ACTION_DOWN, eventTime = SystemClock.uptimeMillis() - REPORT_MS)
        activity.get().touch(MotionEvent.ACTION_UP)
        dataSource.idleVitalsThread()
        Handler(Looper.getMainLooper()).post { ShadowSystemClock.advanceBy(Duration.ofMillis(250)) }
        mainLooper.idle()
        dataSource.answerSettleCheck() // the block is reported, and the moment settles once the main thread answers
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos()) // after the idle gap, ends it

        val stop = ScreenStop(ScreenSource.Activity, screenId, 0L, ScreenStop.Reason.Hidden, screenTag = activity.get())
        args.eventBus.emit(ScreenStop.KEY, stop)
        val written = stop.writtenAttributes()
        assertEquals(2L, written[EmbScreenVitalsAttributes.SMOOTHNESS_SETTLED_FOCAL_MOMENTS])
        assertEquals("the clean one", 1L, written[EmbScreenVitalsAttributes.SMOOTHNESS_SUCCESSFUL_FOCAL_MOMENTS])
        val durations = checkNotNull(written[EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_MOMENT_DURATIONS]) as String
        assertEquals("both moments in the histogram", 2L, durations.split(',').sumOf { it.toLong() })
        assertEquals(1L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT])
        // late by the block less the probe's pace
        assertEquals(234L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS])
        assertEquals(234L, written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS])
        assertEquals(
            "the slow tap's, the longer of the two",
            REPORT_MS,
            written[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS],
        )
        dataSource.onDataCaptureDisabled()
    }

    @Test
    fun `a clean moment records no span`() {
        val (dataSource, args) = createDataSource(spanLimit = 10, responsivenessEnabled = true)
        val activity = dataSource.startScreen()

        activity.get().touch(MotionEvent.ACTION_DOWN)
        activity.get().touch(MotionEvent.ACTION_UP)
        dataSource.idleVitalsThread()
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos())
        dataSource.stopScreen(activity, args.eventBus)

        assertTrue(args.destination.completedSpans().isEmpty())
    }

    @Test
    fun `a moment opened by a move records its span without a dispatch delay`() {
        val (dataSource, args) = createDataSource(spanLimit = 10, responsivenessEnabled = true)
        val activity = dataSource.startScreen()

        activity.get().touch(MotionEvent.ACTION_MOVE)
        dataSource.idleVitalsThread()
        // a move carries no dispatch delay, so a janky frame marks the moment
        dataSource.renderFrameOnVitalsThread(activity.get(), vsyncNanos = nowNanos(), totalNanos = JANKY_FRAME_NANOS)
        dataSource.stopScreen(activity, args.eventBus)

        val attributes = args.focalMomentSpans().single().attributes
        assertFalse(attributes.containsKey(EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS))
        assertFalse("no blocks, so it's left off", attributes.containsKey(EmbFocalMomentAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT))
    }

    @Test
    fun `a screen change from any source interrupts the open moment, and disabling capture removes the screen handlers`() {
        val eventBus = spyk(EventBus(FakeErrorHandler()))
        val (dataSource, args) = createDataSource(spanLimit = 10, responsivenessEnabled = true, eventBus = eventBus)
        val activity = dataSource.startScreen()

        activity.get().touch(MotionEvent.ACTION_DOWN, eventTime = SystemClock.uptimeMillis() - REPORT_MS) // slow enough to report
        dataSource.idleVitalsThread()
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Navigation, 1, 0L, ScreenStop.Reason.Navigated, screenTag = null))
        dataSource.idleVitalsThread()
        assertEquals(1, args.focalMomentSpans().size)

        dataSource.onDataCaptureDisabled()
        // the focal moment tracker's and the screen vitals writer's
        verify(exactly = 2) { eventBus.removeHandler(ScreenStart.KEY, any()) }
        verify(exactly = 2) { eventBus.removeHandler(ScreenStop.KEY, any()) }
    }

    @Test
    fun `with interaction responsiveness disabled a slow touch neither probes the main thread nor marks its moment`() {
        val (dataSource, args) = createDataSource(spanLimit = 10)
        val activity = dataSource.startScreen()
        val nextBeforeTouch = mainLooper.nextScheduledTaskTime

        activity.get().touch(MotionEvent.ACTION_DOWN, eventTime = SystemClock.uptimeMillis() - REPORT_MS) // slow enough to report if on
        dataSource.idleVitalsThread()
        mainLooper.idle()
        assertEquals("the touch scheduled no probe message", nextBeforeTouch, mainLooper.nextScheduledTaskTime)

        dataSource.stopScreen(activity, args.eventBus)
        assertTrue(args.focalMomentSpans().isEmpty())
    }

    @Test
    fun `focal moment spans share the vitals span limit`() {
        val (dataSource, args) = createDataSource(spanLimit = 1, responsivenessEnabled = true)
        dataSource.emit(1)
        val activity = dataSource.startScreen()

        activity.get().touch(MotionEvent.ACTION_DOWN, eventTime = SystemClock.uptimeMillis() - REPORT_MS) // slow enough to report
        dataSource.idleVitalsThread()
        dataSource.stopScreen(activity, args.eventBus)

        assertEquals(1, args.destination.completedSpans().size)
        assertTrue("dropped at the shared limit", args.focalMomentSpans().isEmpty())
    }

    @Test
    fun `disabling data capture leaves no probe message queued`() {
        val (dataSource, _) = createDataSource(spanLimit = 10, responsivenessEnabled = true)
        val activity = dataSource.startScreen()
        val nextBeforeTouch = mainLooper.nextScheduledTaskTime
        activity.get().touch(MotionEvent.ACTION_DOWN)
        dataSource.idleVitalsThread()
        assertEquals("the open moment probes from now", Duration.ofMillis(SystemClock.uptimeMillis()), mainLooper.nextScheduledTaskTime)

        val vitalsThread = checkNotNull(dataSource.vitalsScheduler).handler.looper.thread
        dataSource.onDataCaptureDisabled()
        vitalsThread.join(TIMEOUT_MS)
        mainLooper.idle()

        assertEquals("the probe message is gone", nextBeforeTouch, mainLooper.nextScheduledTaskTime)
    }

    @Test
    fun `a part that fails to build when data capture is enabled stops the Vitals thread it started`() {
        // read only once the Vitals thread has started, by the focal moment tracker
        val failingConfig = object : VitalsConfig by VitalsConfig() {
            override val smoothnessIdleThresholdMs: Long get() = error("unreadable config")
        }
        val (dataSource, _) = createDataSource(spanLimit = 10, vitalsConfig = failingConfig)
        val running = vitalsThreads()

        assertThrows(IllegalStateException::class.java) { dataSource.onDataCaptureEnabled() }

        (vitalsThreads() - running).forEach { thread ->
            thread.join(TIMEOUT_MS)
            assertFalse("the Vitals thread was stopped", thread.isAlive)
        }
        assertNull(dataSource.vitalsScheduler)
    }

    // Other tests leave their data sources enabled, so their Vitals threads may still be running.
    private fun vitalsThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name == "emb-vitals" }.toSet()

    /** Enables data capture and resumes an activity, so its window reports touches to the focal moment tracker. */
    private fun VitalsDataSource.startScreen(): ActivityController<Activity> {
        onDataCaptureEnabled()
        val activity = buildActivity(Activity::class.java).setup()
        mainLooper.idle()
        idleVitalsThread()
        return activity
    }

    /**
     * Pauses [activity] and emits its screen stop on [eventBus], as the screen data source does, which interrupts any open focal
     * moment; then waits for its results to be emitted.
     */
    private fun VitalsDataSource.stopScreen(activity: ActivityController<Activity>, eventBus: EventBus) {
        activity.pause()
        eventBus.emit(
            ScreenStop.KEY,
            ScreenStop(ScreenSource.Activity, activity.get().hashCode(), 0L, ScreenStop.Reason.Hidden, screenTag = activity.get()),
        )
        idleVitalsThread()
    }

    /** Counts one frame spanning [expectedFrames] vsyncs, dropped or not, as the collector counts it on the Vitals thread. */
    private fun VitalsDataSource.countFrames(dropped: Boolean, expectedFrames: Int) =
        vitalsCollector.onFrame(0L, 0L, jankNanos = if (dropped) 1L else 0L, stuckNanos = 0L, expectedFrames = expectedFrames)

    private fun VitalsDataSource.idleVitalsThread() = shadowOf(checkNotNull(vitalsScheduler).handler.looper).idle()

    /**
     * Runs a settle that has come due on the Vitals thread, lets the main thread answer its check straight away, and handles the
     * answer, so a quiet moment settles.
     */
    private fun VitalsDataSource.answerSettleCheck() {
        idleVitalsThread()
        mainLooper.idle()
        idleVitalsThread()
    }

    private fun Activity.touch(action: Int, eventTime: Long = SystemClock.uptimeMillis()) {
        val event = MotionEvent.obtain(eventTime, eventTime, action, 0f, 0f, 0)
        window.callback.dispatchTouchEvent(event)
        event.recycle()
    }

    /** Delivers one frame that took [durationMs] to render to this window's frame-metrics listeners. */
    private fun Activity.renderFrame(durationMs: Long) {
        val frame = FrameMetricsBuilder().setMetric(FrameMetrics.DRAW_DURATION, durationMs * 1_000_000L).build()
        shadowOf(window).reportOnFrameMetricsAvailable(frame)
    }

    /**
     * Delivers one frame, which became visible at [vsyncNanos] after rendering for [totalNanos] (on time by default), to
     * [activity]'s frame-metrics listeners on the Vitals thread, where the platform delivers them, and waits for it to be handled.
     */
    private fun VitalsDataSource.renderFrameOnVitalsThread(
        activity: Activity,
        vsyncNanos: Long,
        totalNanos: Long = 0L,
    ) {
        val frame = FrameMetricsBuilder()
            .setMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP, vsyncNanos - totalNanos)
            .setMetric(FrameMetrics.VSYNC_TIMESTAMP, vsyncNanos)
            .setMetric(FrameMetrics.DRAW_DURATION, totalNanos) // the frame's total duration is the sum of its stages
            .build()
        checkNotNull(vitalsScheduler).handler.post { shadowOf(activity.window).reportOnFrameMetricsAvailable(frame) }
        idleVitalsThread()
    }

    private fun nowNanos() = SystemClock.uptimeMillis() * 1_000_000L

    private val Int.ms: Long get() = this * 1_000_000L

    private fun FakeInstrumentationArgs.focalMomentSpans(): List<FakeSpanToken> =
        destination.completedSpans().filter { it.name == "focal-moment" }

    private fun FakeInstrumentationArgs.collectScreenAttributes(): Map<String, Any> {
        val attributes = mutableMapOf<String, Any>()
        navigationTrackingService.collectScreenAttributes(attributes::set)
        return attributes
    }

    private fun screenFrameAttributes(dropped: Int, expected: Int) = mapOf(
        EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES to dropped.toLong(),
        EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES to expected.toLong(),
    )

    /**
     * Relays the callbacks [VitalsActivityListener] handles onto [eventBus], as the SDK's relay does.
     */
    private class BusRelay(private val eventBus: EventBus) : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
            eventBus.emit(ActivityLifecycle.CREATED, ActivityCreated(activity, savedInstanceState))

        override fun onActivityResumed(activity: Activity) = eventBus.emit(ActivityLifecycle.RESUMED, activity)

        override fun onActivityPaused(activity: Activity) = eventBus.emit(ActivityLifecycle.PAUSED, activity)

        override fun onActivityStarted(activity: Activity) {}

        override fun onActivityStopped(activity: Activity) {}

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

        override fun onActivityDestroyed(activity: Activity) {}
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L

        // the default interaction-responsiveness report threshold
        const val REPORT_MS = 200L

        // 250ms at 60Hz overruns its 33ms budget by 217ms: 13 reference frames, past the default smoothness report threshold of 10
        const val JANKY_FRAME_NANOS = 250_000_000L
    }
}
