package io.embrace.android.embracesdk.internal.instrumentation.view

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class ActivityViewTrackerTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var viewDataSource: ViewDataSource
    private lateinit var firstActivity: Activity
    private lateinit var secondActivity: SecondTestActivity

    @Before
    fun setUp() {
        createDataSources(FakeInstrumentationArgs())
        firstActivity = Activity()
        secondActivity = SecondTestActivity()
    }

    @Test
    fun `starting an activity ends the previous automatic span`() {
        startActivity(firstActivity)
        args.clock.tick(1000L)
        startActivity(Activity())
        args.clock.tick(1000L)
        startActivity(secondActivity)

        val (firstSpan, secondSpan, thirdSpan) = args.destination.createdSpans
        verifyViewSpan(firstSpan, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = false)
        verifyViewSpan(secondSpan, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = false)
        verifyViewSpan(thirdSpan, name = SECOND_ACTIVITY_NAME, isManual = false, isRecording = true)
        assertEquals(secondSpan.startTimeMs, firstSpan.endTimeMs)
        assertEquals(args.clock.now(), secondSpan.endTimeMs)
    }

    @Test
    fun `stopping any activity ends the open automatic span`() {
        startActivity(firstActivity)
        startActivity(secondActivity)
        args.clock.tick(1000L)
        stopActivity(firstActivity)

        val spans = args.destination.createdSpans
        verifyViewSpan(spans[1], name = SECOND_ACTIVITY_NAME, isManual = false, isRecording = false)
        assertEquals(args.clock.now(), spans[1].endTimeMs)

        stopActivity(secondActivity)
        startActivity(secondActivity)
        assertEquals(3, spans.size)
        verifyViewSpan(spans[2], name = SECOND_ACTIVITY_NAME, isManual = false, isRecording = true)
    }

    @Test
    fun `activity capture never ends a manual view even one with the activity's name`() {
        viewDataSource.startView(name = "chat_bubble", isManual = true)
        viewDataSource.startView(name = FIRST_ACTIVITY_NAME, isManual = true)
        startActivity(firstActivity)

        val (otherManualSpan, manualSpan, automaticSpan) = args.destination.createdSpans
        verifyViewSpan(manualSpan, name = FIRST_ACTIVITY_NAME, isManual = true, isRecording = true)
        verifyViewSpan(automaticSpan, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = true)

        viewDataSource.endView(name = FIRST_ACTIVITY_NAME, isManual = true)
        verifyViewSpan(manualSpan, name = FIRST_ACTIVITY_NAME, isManual = true, isRecording = false)
        verifyViewSpan(automaticSpan, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = true)

        viewDataSource.startView(name = FIRST_ACTIVITY_NAME, isManual = true)
        stopActivity(firstActivity)
        verifyViewSpan(automaticSpan, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = false)
        verifyViewSpan(otherManualSpan, name = "chat_bubble", isManual = true, isRecording = true)
        verifyViewSpan(
            args.destination.createdSpans.last(),
            name = FIRST_ACTIVITY_NAME,
            isManual = true,
            isRecording = true,
        )
    }

    @Test
    fun `activity capture shares fragmentLimit with manual views`() {
        createDataSources(
            FakeInstrumentationArgs(
                configService = FakeConfigService(
                    config = EmbraceConfig(
                        breadcrumb = { BreadcrumbConfig(fragmentLimit = { 2 }) },
                    ),
                ),
            ),
        )

        startActivity(firstActivity)
        assertTrue(viewDataSource.startView(name = "manual_view", isManual = true))
        startActivity(secondActivity)

        val spans = args.destination.createdSpans
        assertEquals(2, spans.size)
        verifyViewSpan(spans[0], name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = false)
        verifyViewSpan(spans[1], name = "manual_view", isManual = true, isRecording = true)

        viewDataSource.resetDataCaptureLimits()
        startActivity(secondActivity)

        assertEquals(3, spans.size)
        verifyViewSpan(spans[2], name = SECOND_ACTIVITY_NAME, isManual = false, isRecording = true)
    }

    @Test
    fun `activity events are ignored once data capture is disabled`() {
        startActivity(firstActivity)
        viewDataSource.onDataCaptureDisabled()
        startActivity(secondActivity)
        stopActivity(firstActivity)

        val span = args.destination.createdSpans.single()
        verifyViewSpan(span, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = true)
    }

    @Test
    fun `an activity view stays tracked until it is ended successfully`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        var clockFails = false
        val fakeArgs = FakeInstrumentationArgs(errorHandler = errorHandler)
        val failingArgs = object : InstrumentationArgs by fakeArgs {
            override val clock: Clock = Clock { if (clockFails) error("clock failure") else 1000L }
        }
        viewDataSource = ViewDataSource(args = failingArgs, captureActivities = true)
        viewDataSource.onDataCaptureEnabled()

        fakeArgs.eventBus.emit(ActivityLifecycle.STARTED, firstActivity)
        clockFails = true
        fakeArgs.eventBus.emit(ActivityLifecycle.STARTED, Activity())
        fakeArgs.eventBus.emit(ActivityLifecycle.STOPPED, firstActivity)
        val span = fakeArgs.destination.createdSpans.single()
        verifyViewSpan(span, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = true)

        clockFails = false
        fakeArgs.eventBus.emit(ActivityLifecycle.STOPPED, firstActivity)
        verifyViewSpan(span, name = FIRST_ACTIVITY_NAME, isManual = false, isRecording = false)
        assertEquals(2, errorHandler.sdkErrorMessages.size)
    }

    private fun createDataSources(instrumentationArgs: FakeInstrumentationArgs) {
        args = instrumentationArgs
        viewDataSource = ViewDataSource(args = args, captureActivities = true)
        viewDataSource.onDataCaptureEnabled()
    }

    private fun startActivity(activity: Activity) = args.eventBus.emit(ActivityLifecycle.STARTED, activity)

    private fun stopActivity(activity: Activity) = args.eventBus.emit(ActivityLifecycle.STOPPED, activity)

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

    private class SecondTestActivity : Activity()

    private companion object {
        val FIRST_ACTIVITY_NAME: String = Activity::class.java.name
        val SECOND_ACTIVITY_NAME: String = SecondTestActivity::class.java.name
    }
}
