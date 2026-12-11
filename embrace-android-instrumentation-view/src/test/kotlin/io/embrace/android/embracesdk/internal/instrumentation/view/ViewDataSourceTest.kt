package io.embrace.android.embracesdk.internal.instrumentation.view

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.attrs.asPair
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class ViewDataSourceTest {

    private lateinit var dataSource: ViewDataSource
    private lateinit var args: FakeInstrumentationArgs

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs()
        dataSource = ViewDataSource(args = args, captureActivities = false)
        dataSource.onDataCaptureEnabled()
    }

    @Test
    fun `startView creates a recording span of each kind`() {
        val startTimeMs = args.clock.now()
        assertTrue(dataSource.startView(name = "automatic_view", isManual = false))
        assertTrue(dataSource.startView(name = "manual_view", isManual = true))

        val (automaticSpan, manualSpan) = args.destination.createdSpans
        assertEquals(
            mapOf(
                EmbViewAttributes.VIEW_NAME to "automatic_view",
                EmbType.Ux.View.asPair(),
            ),
            automaticSpan.attributes,
        )
        assertEquals(startTimeMs, automaticSpan.startTimeMs)
        verifyViewSpan(automaticSpan, name = "automatic_view", isManual = false, isRecording = true)
        verifyViewSpan(manualSpan, name = "manual_view", isManual = true, isRecording = true)
    }

    @Test
    fun `empty names are rejected and ending a view that is not open succeeds`() {
        assertFalse(dataSource.startView(name = "", isManual = true))
        assertFalse(dataSource.startView(name = "", isManual = false))
        assertFalse(dataSource.endView(name = "", isManual = true))
        assertFalse(dataSource.endView(name = "", isManual = false))
        assertTrue(dataSource.endView(name = "unknown_view", isManual = true))
        assertTrue(dataSource.endView(name = "unknown_view", isManual = false))
        assertTrue(args.destination.createdSpans.isEmpty())
    }

    @Test
    fun `starting a view ends the earlier view of the same name and kind where the new one starts`() {
        dataSource.startView(name = "my_fragment", isManual = true)
        dataSource.startView(name = "another_fragment", isManual = true)
        args.clock.tick(1000L)
        dataSource.startView(name = "my_fragment", isManual = true)

        val (firstSpan, otherSpan, secondSpan) = args.destination.createdSpans
        verifyViewSpan(firstSpan, name = "my_fragment", isManual = true, isRecording = false)
        verifyViewSpan(otherSpan, name = "another_fragment", isManual = true, isRecording = true)
        verifyViewSpan(secondSpan, name = "my_fragment", isManual = true, isRecording = true)
        assertEquals(secondSpan.startTimeMs, firstSpan.endTimeMs)
    }

    @Test
    fun `manual and automatic views with the same name are started and ended independently`() {
        dataSource.startView(name = VIEW_NAME, isManual = false)
        dataSource.startView(name = VIEW_NAME, isManual = true)
        dataSource.startView(name = VIEW_NAME, isManual = false)

        val (firstAutomaticSpan, manualSpan, secondAutomaticSpan) = args.destination.createdSpans
        verifyViewSpan(firstAutomaticSpan, name = VIEW_NAME, isManual = false, isRecording = false)
        verifyViewSpan(manualSpan, name = VIEW_NAME, isManual = true, isRecording = true)
        verifyViewSpan(secondAutomaticSpan, name = VIEW_NAME, isManual = false, isRecording = true)

        args.clock.tick(1000L)
        assertTrue(dataSource.endView(name = VIEW_NAME, isManual = true))
        verifyViewSpan(manualSpan, name = VIEW_NAME, isManual = true, isRecording = false)
        verifyViewSpan(secondAutomaticSpan, name = VIEW_NAME, isManual = false, isRecording = true)
        assertEquals(args.clock.now(), manualSpan.endTimeMs)

        assertTrue(dataSource.endView(name = VIEW_NAME, isManual = false))
        verifyViewSpan(secondAutomaticSpan, name = VIEW_NAME, isManual = false, isRecording = false)
    }

    @Test
    fun `manual and automatic views share fragmentLimit until it resets`() {
        useFragmentLimit(3)

        assertTrue(dataSource.startView(name = "automatic_view", isManual = false))
        assertTrue(dataSource.startView(name = "manual_view", isManual = true))
        assertTrue(dataSource.startView(name = "another_automatic_view", isManual = false))
        assertFalse(dataSource.startView(name = "another_manual_view", isManual = true))
        assertFalse(dataSource.startView(name = "third_automatic_view", isManual = false))
        assertFalse(dataSource.startView(name = "manual_view", isManual = true))

        val spans = args.destination.createdSpans
        assertEquals(3, spans.size)
        verifyViewSpan(spans[1], name = "manual_view", isManual = true, isRecording = false)

        dataSource.resetDataCaptureLimits()
        assertTrue(dataSource.startView(name = "another_manual_view", isManual = true))
        assertEquals(4, args.destination.createdSpans.size)
    }

    @Test
    fun `fragmentLimit caps how many manual views are open at once`() {
        val telemetryService = FakeInternalTelemetryService()
        args = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    breadcrumb = { BreadcrumbConfig(fragmentLimit = { 2 }) },
                ),
            ),
            telemetryService = telemetryService,
        )
        dataSource = ViewDataSource(args = args, captureActivities = false)
        assertTrue(dataSource.startView(name = "first_view", isManual = true))
        assertTrue(dataSource.startView(name = "second_view", isManual = true))
        dataSource.resetDataCaptureLimits()

        assertFalse(dataSource.startView(name = "third_view", isManual = true))
        assertEquals(listOf("view_data_source" to AppliedLimitType.Drop), telemetryService.appliedLimits)
        assertTrue(dataSource.startView(name = "automatic_view", isManual = false))
        assertTrue(dataSource.startView(name = "second_view", isManual = true))
        assertTrue(dataSource.endView(name = "first_view", isManual = true))
        dataSource.resetDataCaptureLimits()
        assertTrue(dataSource.startView(name = "third_view", isManual = true))

        val spans = args.destination.createdSpans
        assertEquals(5, spans.size)
        verifyViewSpan(spans[0], name = "first_view", isManual = true, isRecording = false)
        verifyViewSpan(spans[1], name = "second_view", isManual = true, isRecording = false)
        verifyViewSpan(spans[3], name = "second_view", isManual = true, isRecording = true)
        verifyViewSpan(spans[4], name = "third_view", isManual = true, isRecording = true)
    }

    @Test
    fun `activity lifecycle events do not start or end views when activity capture is off`() {
        val activity = Activity()
        dataSource.startView(name = "manual_view", isManual = true)

        args.eventBus.emit(ActivityLifecycle.STARTED, activity)
        args.eventBus.emit(ActivityLifecycle.STOPPED, activity)

        verifyViewSpan(args.destination.createdSpans.single(), name = "manual_view", isManual = true, isRecording = true)
    }

    @Test
    fun `concurrent startView and endView calls all succeed without SDK errors`() {
        val iterations = 100
        useFragmentLimit(iterations)
        val failures = AtomicInteger(0)
        val latch = CountDownLatch(2)

        val starter = Thread {
            repeat(iterations) { index ->
                if (!dataSource.startView(name = "view_$index", isManual = index % 2 == 0)) {
                    failures.incrementAndGet()
                }
            }
            latch.countDown()
        }
        val ender = Thread {
            repeat(iterations) { index ->
                if (!dataSource.endView(name = "view_$index", isManual = index % 2 == 0)) {
                    failures.incrementAndGet()
                }
            }
            latch.countDown()
        }

        starter.start()
        ender.start()
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        assertTrue(args.errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a failure inside startView or endView is recorded, returns false and leaves the view to end later`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        var clockFails = false
        val fakeArgs = FakeInstrumentationArgs(errorHandler = errorHandler)
        val failingArgs = object : InstrumentationArgs by fakeArgs {
            override val clock: Clock = Clock { if (clockFails) error("clock failure") else 1000L }
        }
        dataSource = ViewDataSource(args = failingArgs, captureActivities = false)
        assertTrue(dataSource.startView(name = "my_view", isManual = true))

        clockFails = true
        assertFalse(dataSource.startView(name = "my_view", isManual = true))
        assertFalse(dataSource.endView(name = "my_view", isManual = true))
        assertEquals(
            List(2) { SdkErrorType.DataSourceDataCaptureFail.toString() },
            errorHandler.sdkErrorMessages.map { it.msg },
        )

        clockFails = false
        assertTrue(dataSource.endView(name = "my_view", isManual = true))
        assertFalse(fakeArgs.destination.createdSpans.single().isRecording())
    }

    private fun useFragmentLimit(limit: Int) {
        args = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    breadcrumb = { BreadcrumbConfig(fragmentLimit = { limit }) },
                ),
            ),
        )
        dataSource = ViewDataSource(args = args, captureActivities = false)
        dataSource.onDataCaptureEnabled()
    }

    private fun verifyViewSpan(span: FakeSpanToken, name: String, isManual: Boolean, isRecording: Boolean) {
        assertEquals(EmbType.Ux.View, span.type)
        assertEquals(name, span.attributes[EmbViewAttributes.VIEW_NAME])
        assertEquals(isRecording, span.isRecording())
        if (isManual) {
            assertEquals("true", span.attributes[EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION])
        } else {
            assertNull(span.attributes[EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION])
        }
    }

    private companion object {
        const val VIEW_NAME = "MainActivity"
    }
}
