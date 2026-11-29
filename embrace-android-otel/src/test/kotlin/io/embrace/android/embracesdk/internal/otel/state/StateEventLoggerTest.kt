package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.StateWindow
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.LogAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class StateEventLoggerTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private val emitted = mutableListOf<Pair<LogRecordData, Context>>()

    @Test
    fun `emitting an event produces a log with the supplied name, severity and timestamps but no body or span context`() {
        val otel = otel(
            object : LogRecordProcessor {
                override fun onEmit(log: ReadWriteLogRecord, context: Context) {
                    emitted.add(log.toLogRecordData() to context)
                }

                override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
                override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
            },
        )

        stateEventLogger(otel).emit("emb.app.state.change", timeMs = 1_000L, observedTimeMs = 1_005L) {
            setStringAttribute("emb.app.state.name", "network")
        }

        val (log, context) = emitted.single()
        assertEquals("emb.app.state.change", log.eventName)
        assertEquals(SeverityNumber.INFO, log.severityNumber)
        assertEquals(9, log.severityNumber?.ordinal)
        assertEquals("INFO", log.severityText)
        assertNull(log.body)
        assertFalse(log.spanContext.isValid)
        assertEquals(1_000L.millisToNanos(), log.timestamp)
        assertEquals(1_005L.millisToNanos(), log.observedTimestamp)
        assertTrue(context.isForAppReceiversOnly())
        assertEquals("network", log.attributes["emb.app.state.name"])
    }

    @Test
    fun `an event reaches the app's exporters only and carries none of what is stored logs carry`() {
        val window = StateWindow().apply {
            add(StateSnapshot.EMPTY.with(1L, "network", StateValue("wifi")), 1L)
        }
        val association = StateAssociation(window, appReceivesLogs = true, appReceivesSpans = false, verbose = false)
        val split = RecordingSplitLogRecordExporter()
        val processor = EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { mapOf("session-attr" to "foo") },
            logRecordExporter = FakeLogRecordExporter(),
            stateStamper = LogStateStamper(association, split),
            appReceiversExporter = split,
        )

        stateEventLogger(otel(processor)).emit("emb.app.state.change", timeMs = 1_000L, observedTimeMs = 1_005L) {
            setStringAttribute("emb.app.state.name", "network")
        }

        assertTrue(split.stored.isEmpty())
        val handed = split.handedToApp.single()
        assertEquals("network", handed["emb.app.state.name"])
        assertTrue(handed.containsKey(LogAttributes.LOG_RECORD_UID))
        assertFalse(handed.containsKey("session-attr"))
        assertFalse(handed.containsKey(StateAttributes.SEQ))
        assertFalse(handed.containsKey(StateAttributes.VALUE_PREFIX + "network"))
    }

    private fun otel(processor: LogRecordProcessor): OpenTelemetry = createSdkOtelInstance(
        useKotlinSdk = otelSdkMode.useKotlinSdk,
        loggerProvider = { export { processor } },
        clock = FakeOtelKotlinClock(FakeClock()),
    )

    private fun stateEventLogger(otel: OpenTelemetry) = StateEventLogger(
        loggerSupplier = { otel.loggerProvider.getLogger("test-logger") },
        openTelemetrySupplier = { otel },
    )

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
