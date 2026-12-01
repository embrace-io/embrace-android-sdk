package io.embrace.android.embracesdk.internal.instance

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.config.instrumented.schema.StateRendering
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.opentelemetry.kotlin.logging.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class StateV2RuntimeTest {

    private fun runtime(external: ExternalOtelConfig, rendering: StateRendering? = null, sdkStartMs: Long = 5_000) =
        createStateV2Runtime(
            clock = FakeClock(10_000),
            sdkStartTimeMs = sdkStartMs,
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = FakeErrorHandler(),
            externalOtelConfig = external,
            rendering = rendering,
            replayWorker = fakeBackgroundWorker(),
            loggerProvider = { error("no logger in this test") as Logger },
            processIdentifierProvider = { "process" },
        )

    @Test
    fun `an app with only span receivers gets the verbose rendering and no replay by default`() {
        val r = runtime(ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) })
        assertTrue(r.otel.verbose)
        assertFalse(r.otel.plainOnLogs)
        assertNull(r.replay)
        assertNotNull(r.otel.holds)
    }

    @Test
    fun `log receivers default to association with per-state attributes and replay`() {
        val r = runtime(
            ExternalOtelConfig().apply {
                addSpanExporter(FakeSpanExporter())
                addLogExporter(FakeLogRecordExporter())
            },
        )
        assertFalse(r.otel.verbose)
        assertTrue(r.otel.plainOnLogs)
        assertNotNull(r.replay)
        assertNull(r.otel.holds)
    }

    @Test
    fun `nothing is built for an app with no receivers of its own`() {
        val r = runtime(ExternalOtelConfig())
        assertFalse(r.otel.plainOnLogs)
        assertNull(r.replay)
        assertNull(r.otel.holds)
    }

    @Test
    fun `the rendering an app chooses in config wins over the default`() {
        val logs = ExternalOtelConfig().apply {
            addLogExporter(FakeLogRecordExporter())
            addSpanExporter(FakeSpanExporter())
        }
        assertTrue(runtime(logs, StateRendering.VERBOSE).otel.verbose)
        val spansOnly = ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) }
        assertFalse(runtime(spansOnly, StateRendering.ASSOCIATION).otel.verbose)
    }

    @Test
    fun `the earliest time a report may carry is never later than the SDK's start`() {
        val r = runtime(ExternalOtelConfig(), sdkStartMs = 5_000)
        assertTrue(r.context.processStartMs <= 5_000)
        assertEquals(r.context.processStartMs, runtime(ExternalOtelConfig(), sdkStartMs = 5_000).context.processStartMs)
    }
}
