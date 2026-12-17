package io.embrace.android.embracesdk.internal.instrumentation.view

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Target path:
 * embrace-android-instrumentation-view/src/test/kotlin/io/embrace/android/embracesdk/internal/instrumentation/view/RedTeamViewTrackingTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-instrumentation-view:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.instrumentation.view.RedTeamViewTrackingTest"
 */
internal class RedTeamViewTrackingTest {

    @Test
    fun `long and unicode view names are started and ended cleanly`() {
        val args = FakeInstrumentationArgs()
        val dataSource = ViewDataSource(args = args, captureActivities = false)
        val longName = "v".repeat(2_048)
        val unicodeName = "画面_αβγ_🚀"

        assertTrue(dataSource.startView(name = longName, isManual = true))
        assertTrue(dataSource.startView(name = unicodeName, isManual = true))
        assertEquals(2, args.destination.createdSpans.size)
        assertEquals(longName, args.destination.createdSpans[0].attributes[EmbViewAttributes.VIEW_NAME])
        assertEquals(unicodeName, args.destination.createdSpans[1].attributes[EmbViewAttributes.VIEW_NAME])

        assertTrue(dataSource.endView(name = longName, isManual = true))
        assertTrue(dataSource.endView(name = unicodeName, isManual = true))
        assertFalse(args.destination.createdSpans[0].isRecording())
        assertFalse(args.destination.createdSpans[1].isRecording())
    }

    @Test
    fun `non-recording span token returns false, is not tracked, and still ends earlier view of same name`() {
        val fakeArgs = FakeInstrumentationArgs()
        var returnNonRecording = false
        val destination = object : TelemetryDestination by fakeArgs.destination {
            override fun startSpanCapture(
                schemaType: SchemaType,
                startTimeMs: Long,
                name: String,
                parentSpanId: String?,
                parentTraceId: String?,
                autoTerminate: Boolean,
                private: Boolean,
                timeoutMs: Long?,
            ): SpanToken {
                val token = fakeArgs.destination.startSpanCapture(
                    schemaType = schemaType,
                    startTimeMs = startTimeMs,
                    name = name,
                    parentSpanId = parentSpanId,
                    parentTraceId = parentTraceId,
                    autoTerminate = autoTerminate,
                    private = private,
                    timeoutMs = timeoutMs,
                )
                if (returnNonRecording) {
                    token.discard()
                }
                return token
            }
        }
        val args = object : InstrumentationArgs by fakeArgs {
            override val destination: TelemetryDestination = destination
        }
        val dataSource = ViewDataSource(args = args, captureActivities = false)

        assertTrue(dataSource.startView(name = "home", isManual = true))
        val firstSpan = fakeArgs.destination.createdSpans.single()
        assertTrue(firstSpan.isRecording())

        returnNonRecording = true
        assertFalse(dataSource.startView(name = "home", isManual = true))
        assertFalse(firstSpan.isRecording())

        // Untracked non-recording token must not occupy an open manual slot.
        returnNonRecording = false
        assertTrue(dataSource.startView(name = "home", isManual = true))
        assertTrue(fakeArgs.destination.createdSpans.last().isRecording())
    }

    @Test
    fun `throwing SpanToken stop leaves view tracked in ViewDataSource and ActivityViewTracker until stop succeeds`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val fakeArgs = FakeInstrumentationArgs(errorHandler = errorHandler)
        var stopFails = false
        val destination = object : TelemetryDestination by fakeArgs.destination {
            override fun startSpanCapture(
                schemaType: SchemaType,
                startTimeMs: Long,
                name: String,
                parentSpanId: String?,
                parentTraceId: String?,
                autoTerminate: Boolean,
                private: Boolean,
                timeoutMs: Long?,
            ): SpanToken {
                val delegate = fakeArgs.destination.startSpanCapture(
                    schemaType = schemaType,
                    startTimeMs = startTimeMs,
                    name = name,
                    parentSpanId = parentSpanId,
                    parentTraceId = parentTraceId,
                    autoTerminate = autoTerminate,
                    private = private,
                    timeoutMs = timeoutMs,
                )
                return object : SpanToken by delegate {
                    override fun stop(endTimeMs: Long?, errorCode: ErrorCodeAttribute?) {
                        if (stopFails) {
                            error("stop failed")
                        }
                        delegate.stop(endTimeMs, errorCode)
                    }
                }
            }
        }
        val args = object : InstrumentationArgs by fakeArgs {
            override val destination: TelemetryDestination = destination
        }
        val dataSource = ViewDataSource(args = args, captureActivities = true)
        dataSource.onDataCaptureEnabled()

        val activity = Activity()
        fakeArgs.eventBus.emit(ActivityLifecycle.STARTED, activity)
        assertTrue(dataSource.startView(name = "manual", isManual = true))

        stopFails = true
        fakeArgs.eventBus.emit(ActivityLifecycle.STOPPED, activity)
        assertFalse(dataSource.endView(name = "manual", isManual = true))
        assertTrue(fakeArgs.destination.createdSpans[0].isRecording())
        assertTrue(fakeArgs.destination.createdSpans[1].isRecording())
        assertEquals(
            List(2) { SdkErrorType.DataSourceDataCaptureFail.toString() },
            errorHandler.sdkErrorMessages.map { it.msg },
        )

        stopFails = false
        fakeArgs.eventBus.emit(ActivityLifecycle.STOPPED, activity)
        assertTrue(dataSource.endView(name = "manual", isManual = true))
        assertFalse(fakeArgs.destination.createdSpans[0].isRecording())
        assertFalse(fakeArgs.destination.createdSpans[1].isRecording())
    }

    @Test
    fun `concurrent manual views and activity lifecycle events complete without deadlock or errors`() {
        val iterations = 100
        val args = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    breadcrumb = { BreadcrumbConfig(fragmentLimit = { iterations * 4 }) },
                ),
            ),
        )
        val dataSource = ViewDataSource(args = args, captureActivities = true)
        dataSource.onDataCaptureEnabled()

        val failures = AtomicInteger(0)
        val latch = CountDownLatch(2)

        val manualThread = Thread {
            repeat(iterations) { index ->
                if (!dataSource.startView(name = "manual_$index", isManual = true)) {
                    failures.incrementAndGet()
                }
                if (!dataSource.endView(name = "manual_$index", isManual = true)) {
                    failures.incrementAndGet()
                }
            }
            latch.countDown()
        }
        val activityThread = Thread {
            val activity = Activity()
            repeat(iterations) {
                args.eventBus.emit(ActivityLifecycle.STARTED, activity)
                args.eventBus.emit(ActivityLifecycle.STOPPED, activity)
            }
            latch.countDown()
        }

        manualThread.start()
        activityThread.start()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        assertTrue(args.errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `zero and negative fragmentLimit drop both manual and automatic views`() {
        listOf(0, -1).forEach { limit ->
            val telemetry = FakeInternalTelemetryService()
            val args = FakeInstrumentationArgs(
                configService = FakeConfigService(
                    config = EmbraceConfig(
                        breadcrumb = { BreadcrumbConfig(fragmentLimit = { limit }) },
                    ),
                ),
                telemetryService = telemetry,
            )
            val dataSource = ViewDataSource(args = args, captureActivities = true)
            dataSource.onDataCaptureEnabled()

            assertFalse(dataSource.startView(name = "manual", isManual = true))
            args.eventBus.emit(ActivityLifecycle.STARTED, Activity())

            assertTrue(args.destination.createdSpans.isEmpty())
            assertEquals(
                listOf("view_data_source" to AppliedLimitType.Drop, "view_data_source" to AppliedLimitType.Drop),
                telemetry.appliedLimits,
            )
        }
    }

    @Test
    fun `lowering fragmentLimit dynamically while manual views are open caps further manual views`() {
        val configService = FakeConfigService(
            config = EmbraceConfig(
                breadcrumb = { BreadcrumbConfig(fragmentLimit = { 3 }) },
            ),
        )
        val args = FakeInstrumentationArgs(configService = configService)
        val dataSource = ViewDataSource(args = args, captureActivities = false)

        assertTrue(dataSource.startView(name = "v1", isManual = true))
        assertTrue(dataSource.startView(name = "v2", isManual = true))
        assertTrue(dataSource.startView(name = "v3", isManual = true))
        dataSource.resetDataCaptureLimits()

        configService.config = EmbraceConfig(
            breadcrumb = { BreadcrumbConfig(fragmentLimit = { 1 }) },
        )
        // Restarting v1 ends v1, leaving 2 open (>= 1), so restart returns false.
        assertFalse(dataSource.startView(name = "v1", isManual = true))
        assertFalse(args.destination.createdSpans[0].isRecording())
        assertTrue(args.destination.createdSpans[1].isRecording())
        assertTrue(args.destination.createdSpans[2].isRecording())
    }

    @Test
    fun `captureActivities is read once at registration and takes effect on next launch`() {
        val provider = ViewInstrumentationProvider()
        val configService = FakeConfigService(
            config = EmbraceConfig(
                breadcrumb = { BreadcrumbConfig(captureActivities = { false }) },
            ),
        )
        val args1 = FakeInstrumentationArgs(configService = configService)
        val firstLaunch = checkNotNull(provider.register(args1).invoke()) as ViewDataSource
        firstLaunch.onDataCaptureEnabled()

        // Changing the config mid-launch does not enable activity capture on the existing data source.
        configService.config = EmbraceConfig(
            breadcrumb = { BreadcrumbConfig(captureActivities = { true }) },
        )
        args1.eventBus.emit(ActivityLifecycle.STARTED, Activity())
        assertTrue(args1.destination.createdSpans.isEmpty())

        // A new launch picks up the updated setting.
        val args2 = FakeInstrumentationArgs(configService = configService)
        val secondLaunch = checkNotNull(provider.register(args2).invoke()) as ViewDataSource
        secondLaunch.onDataCaptureEnabled()
        args2.eventBus.emit(ActivityLifecycle.STARTED, Activity())
        assertEquals(1, args2.destination.createdSpans.size)
    }

    @Test
    fun `activity events before enable and unmatched stop are ignored safely`() {
        val args = FakeInstrumentationArgs()
        val dataSource = ViewDataSource(args = args, captureActivities = true)
        val activity = Activity()

        args.eventBus.emit(ActivityLifecycle.STARTED, activity)
        assertTrue(args.destination.createdSpans.isEmpty())

        dataSource.onDataCaptureEnabled()
        args.eventBus.emit(ActivityLifecycle.STOPPED, activity)
        assertTrue(args.destination.createdSpans.isEmpty())

        args.eventBus.emit(ActivityLifecycle.STARTED, activity)
        assertEquals(1, args.destination.createdSpans.size)
        assertTrue(args.destination.createdSpans.single().isRecording())
        assertTrue(args.errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `restarting same activity at fragmentLimit ends previous span and keeps tracker clean`() {
        val args = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    breadcrumb = { BreadcrumbConfig(fragmentLimit = { 1 }) },
                ),
            ),
        )
        val dataSource = ViewDataSource(args = args, captureActivities = true)
        dataSource.onDataCaptureEnabled()
        val activity = Activity()

        args.eventBus.emit(ActivityLifecycle.STARTED, activity)
        assertEquals(1, args.destination.createdSpans.size)
        assertTrue(args.destination.createdSpans[0].isRecording())

        // At limit: second start of same activity ends the first span and does not create a second.
        args.eventBus.emit(ActivityLifecycle.STARTED, activity)
        assertEquals(1, args.destination.createdSpans.size)
        assertFalse(args.destination.createdSpans[0].isRecording())

        // Subsequent stop cleans up openViews without error; after limit reset, next start works.
        args.eventBus.emit(ActivityLifecycle.STOPPED, activity)
        dataSource.resetDataCaptureLimits()
        args.eventBus.emit(ActivityLifecycle.STARTED, activity)
        assertEquals(2, args.destination.createdSpans.size)
        assertTrue(args.destination.createdSpans[1].isRecording())
    }
}
