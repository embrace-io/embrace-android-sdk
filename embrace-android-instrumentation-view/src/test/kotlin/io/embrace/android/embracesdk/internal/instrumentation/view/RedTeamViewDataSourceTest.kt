package io.embrace.android.embracesdk.internal.instrumentation.view

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team tests for the edge cases of ViewDataSource that ViewDataSourceTest does not assert.
 *
 * Belongs at embrace-android-instrumentation-view/src/test/kotlin/io/embrace/android/embracesdk/internal/
 * instrumentation/view/. Run with `./gradlew verify --continue`.
 */
internal class RedTeamViewDataSourceTest {

    @Test
    fun `non-recording span - a start that cannot record returns false, ends the earlier view and tracks nothing`() {
        val fakeArgs = FakeInstrumentationArgs(configService = configWithLimit(3))
        val destination = GatedDestination(fakeArgs.destination)
        val dataSource = ViewDataSource(args = fakeArgs.withDestination(destination), captureActivities = false)

        assertTrue(dataSource.startView(name = "screen", isManual = true))
        fakeArgs.clock.tick(1000L)

        // as when there is no session part: the span service hands back a span that is not recording
        destination.recording = false
        assertFalse(dataSource.startView(name = "screen", isManual = true))
        assertFalse(dataSource.startView(name = "other", isManual = true))
        assertFalse(dataSource.startView(name = "screen", isManual = false))

        // KDoc: "A false return because of ... a span that could not record has still ended the earlier view"
        val first = fakeArgs.destination.createdSpans.first()
        assertFalse(first.isRecording())
        assertEquals(fakeArgs.clock.now(), first.endTimeMs)

        // nothing that failed to record is tracked: with the per-part count reset, the cap of 3 open views is free
        destination.recording = true
        dataSource.resetDataCaptureLimits()
        assertTrue(dataSource.startView(name = "a", isManual = true))
        assertTrue(dataSource.startView(name = "b", isManual = true))
        assertTrue(dataSource.startView(name = "c", isManual = true))
        assertTrue(dataSource.endView(name = "screen", isManual = true))
        assertTrue(fakeArgs.errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `stop throws - a view whose stop fails stays tracked and a later call ends it`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val fakeArgs = FakeInstrumentationArgs(errorHandler = errorHandler)
        val destination = GatedDestination(fakeArgs.destination)
        val dataSource = ViewDataSource(args = fakeArgs.withDestination(destination), captureActivities = false)

        destination.stopFailures = 2
        assertTrue(dataSource.startView(name = "screen", isManual = true))

        // KDoc: "a false return from a caught error may not have" ended the earlier view
        assertFalse(dataSource.endView(name = "screen", isManual = true))
        assertFalse(dataSource.startView(name = "screen", isManual = true))
        assertEquals(1, fakeArgs.destination.createdSpans.size)
        assertTrue(fakeArgs.destination.createdSpans.single().isRecording())
        assertEquals(
            List(2) { SdkErrorType.DataSourceDataCaptureFail.toString() },
            errorHandler.sdkErrorMessages.map { it.msg },
        )

        assertTrue(dataSource.endView(name = "screen", isManual = true))
        assertFalse(fakeArgs.destination.createdSpans.single().isRecording())
    }

    @Test
    fun `input - long and non-ASCII names are tracked by their exact name`() {
        val fakeArgs = FakeInstrumentationArgs()
        val dataSource = ViewDataSource(args = fakeArgs, captureActivities = false)
        val prefix = "x".repeat(10_000)
        val names = listOf(prefix + "1", prefix + "2", "écran 📱 画面", " ", "a\u0000b")

        names.forEach { assertTrue(dataSource.startView(name = it, isManual = true)) }
        assertEquals(names, fakeArgs.destination.createdSpans.map { it.attributes[EmbViewAttributes.VIEW_NAME] })

        assertTrue(dataSource.endView(name = names[0], isManual = true))
        assertEquals(
            listOf(false, true, true, true, true),
            fakeArgs.destination.createdSpans.map { it.isRecording() },
        )
        names.drop(1).forEach { assertTrue(dataSource.endView(name = it, isManual = true)) }
        assertTrue(fakeArgs.destination.createdSpans.none { it.isRecording() })
    }

    @Test
    fun `limits - a zero or negative fragmentLimit records no view of either kind and reports no error`() {
        listOf(0, -1).forEach { limit ->
            val fakeArgs = FakeInstrumentationArgs(configService = configWithLimit(limit))
            val dataSource = ViewDataSource(args = fakeArgs, captureActivities = false)
            assertFalse(dataSource.startView(name = "manual", isManual = true))
            assertFalse(dataSource.startView(name = "automatic", isManual = false))
            assertTrue(dataSource.endView(name = "manual", isManual = true))
            assertTrue(fakeArgs.destination.createdSpans.isEmpty())
            assertTrue(fakeArgs.errorHandler.sdkErrorMessages.isEmpty())
        }
    }

    private fun configWithLimit(limit: Int) = FakeConfigService(
        config = EmbraceConfig(
            breadcrumb = { BreadcrumbConfig(fragmentLimit = { limit }) },
        ),
    )

    private fun FakeInstrumentationArgs.withDestination(replacement: TelemetryDestination): InstrumentationArgs {
        val fakeArgs = this
        return object : InstrumentationArgs by fakeArgs {
            override val destination: TelemetryDestination = replacement
        }
    }

    /**
     * Hands back spans that are not recording while [recording] is false, and tokens whose stop throws
     * [stopFailures] times before it works.
     */
    private class GatedDestination(
        private val delegate: FakeTelemetryDestination,
    ) : TelemetryDestination by delegate {
        var recording = true
        var stopFailures = 0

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
            val token = delegate.startSpanCapture(
                schemaType = schemaType,
                startTimeMs = startTimeMs,
                name = name,
                parentSpanId = parentSpanId,
                parentTraceId = parentTraceId,
                autoTerminate = autoTerminate,
                private = private,
                timeoutMs = timeoutMs,
            )
            if (!recording) {
                token.stop(startTimeMs, null)
                delegate.createdSpans.removeAll { it === token }
            }
            return object : SpanToken by token {
                override fun stop(endTimeMs: Long?, errorCode: ErrorCodeAttribute?) {
                    if (stopFailures > 0) {
                        stopFailures--
                        error("stop failure")
                    }
                    token.stop(endTimeMs, errorCode)
                }
            }
        }
    }
}
