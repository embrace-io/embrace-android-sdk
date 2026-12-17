package io.embrace.android.embracesdk.internal.instrumentation.view

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Red-team tests for the edge cases of ActivityViewTracker that ActivityViewTrackerTest does not assert.
 *
 * Belongs at embrace-android-instrumentation-view/src/test/kotlin/io/embrace/android/embracesdk/internal/
 * instrumentation/view/. Run with `./gradlew verify --continue`.
 */
internal class RedTeamActivityViewTrackerTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var viewDataSource: ViewDataSource

    @Before
    fun setUp() {
        createDataSources(FakeInstrumentationArgs())
    }

    @Test
    fun `lifecycle - an activity started before data capture is enabled gets no view and its stop ends nothing`() {
        args = FakeInstrumentationArgs()
        viewDataSource = ViewDataSource(args = args, captureActivities = true)
        val launch = Activity()

        // the cold-start activity starts before the data source is registered
        start(launch)
        viewDataSource.onDataCaptureEnabled()
        assertTrue(viewDataSource.startView(name = "manual", isManual = true))
        stop(launch)

        val span = args.destination.createdSpans.single()
        assertEquals("manual", span.attributes[EmbViewAttributes.VIEW_NAME])
        assertTrue(span.isRecording())
        assertTrue(args.errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `lifecycle - a stop with no open activity view creates no span and reports no error`() {
        stop(Activity())
        stop(SecondActivity())
        assertTrue(args.destination.createdSpans.isEmpty())
        assertTrue(args.errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `input - two started instances of one activity class share one view that either instance's stop ends`() {
        val first = Activity()
        val second = Activity()
        start(first)
        args.clock.tick(1000L)
        start(second)

        val (firstSpan, secondSpan) = args.destination.createdSpans
        assertFalse(firstSpan.isRecording())
        assertEquals(secondSpan.startTimeMs, firstSpan.endTimeMs)
        assertTrue(secondSpan.isRecording())

        // KDoc: "The span ends when another activity starts or any activity stops."
        args.clock.tick(1000L)
        stop(first)
        assertFalse(secondSpan.isRecording())
        assertEquals(args.clock.now(), secondSpan.endTimeMs)
        stop(second)
        assertEquals(2, args.destination.createdSpans.size)
    }

    @Test
    fun `limits - an activity view is never refused by the cap on open manual views`() {
        createDataSources(
            FakeInstrumentationArgs(
                configService = FakeConfigService(
                    config = EmbraceConfig(
                        breadcrumb = { BreadcrumbConfig(fragmentLimit = { 2 }) },
                    ),
                ),
            ),
        )
        assertTrue(viewDataSource.startView(name = "a", isManual = true))
        assertTrue(viewDataSource.startView(name = "b", isManual = true))
        viewDataSource.resetDataCaptureLimits()

        // two manual views are open, which is the cap for manual views, but an activity view still starts
        start(Activity())
        assertFalse(viewDataSource.startView(name = "c", isManual = true))

        val automatic = args.destination.createdSpans.single {
            it.attributes[EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION] == null
        }
        assertTrue(automatic.isRecording())
    }

    @Test
    fun `concurrency - manual calls on an app thread while activities start and stop neither deadlock nor leak`() {
        val iterations = 500
        createDataSources(
            FakeInstrumentationArgs(
                configService = FakeConfigService(
                    config = EmbraceConfig(
                        breadcrumb = { BreadcrumbConfig(fragmentLimit = { iterations * 4 }) },
                    ),
                ),
            ),
        )
        val first = Activity()
        val second = SecondActivity()
        val manualName = Activity::class.java.name
        val failures = AtomicInteger(0)
        val done = CountDownLatch(2)
        val go = CountDownLatch(1)

        val mainThread = Thread {
            go.await()
            repeat(iterations) {
                start(first)
                start(second)
                stop(first)
                stop(second)
            }
            done.countDown()
        }
        val appThread = Thread {
            go.await()
            repeat(iterations) {
                if (!viewDataSource.startView(name = manualName, isManual = true)) {
                    failures.incrementAndGet()
                }
                if (!viewDataSource.endView(name = manualName, isManual = true)) {
                    failures.incrementAndGet()
                }
            }
            done.countDown()
        }
        mainThread.start()
        appThread.start()
        go.countDown()

        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        assertTrue(args.errorHandler.sdkErrorMessages.isEmpty())
        // every activity stopped and every manual view was ended, so nothing is left open
        assertEquals(0, args.destination.createdSpans.toList().count { it.isRecording() })
    }

    private fun createDataSources(instrumentationArgs: FakeInstrumentationArgs) {
        args = instrumentationArgs
        viewDataSource = ViewDataSource(args = args, captureActivities = true)
        viewDataSource.onDataCaptureEnabled()
    }

    private fun start(activity: Activity) = args.eventBus.emit(ActivityLifecycle.STARTED, activity)

    private fun stop(activity: Activity) = args.eventBus.emit(ActivityLifecycle.STOPPED, activity)

    private class SecondActivity : Activity()
}
