package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.logs.LogService
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class LoggingApiBenchmarks(private val otelSdkMode: OtelSdkMode) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private val logMessages = (1..TOTAL_LOG_COUNT).map { "a really cool log message but it's not structured so it's useless lol $it" }
    private val logAttributes = (1..ATTRIBUTES_PER_LOG).associate { Pair("test-key-$it", "test-long-ish-values-$it") }

    private lateinit var telemetryDestination: TelemetryDestination
    private lateinit var logService: LogService
    private lateinit var logSink: LogSink

    @Before
    fun setup() {
        val harness = TelemetryDestinationHarness(otelSdkMode.useKotlinSdk)
        telemetryDestination = harness.destination
        logService = harness.logService
        logSink = harness.logSink
    }

    @Test
    fun createLogs() {
        benchmarkRule.measureRepeated {
            logMessages.forEach {
                emitLog(message = it)
            }
            verifyAndCleanup()
        }
    }

    @Test
    fun createLogsWithAttributes() {
        benchmarkRule.measureRepeated {
            logMessages.forEach {
                emitLog(message = it, attributes = true)
            }
            verifyAndCleanup()
        }
    }

    /**
     * Enters where the public logging API does, so work that moved between the log service and the log record
     * processor is measured on both sides.
     */
    @Test
    fun createLogsWithAttributesThroughLogService() {
        benchmarkRule.measureRepeated {
            logMessages.forEach {
                logService.log(message = it, severity = LogSeverity.Info, attributes = logAttributes, schemaProvider = SchemaType::Log)
            }
            verifyAndCleanup()
        }
    }

    private fun emitLog(
        message: String,
        attributes: Boolean = false,
    ) {
        telemetryDestination.addLog(
            schemaType = SchemaType.Log(
                TelemetryAttributes(
                    customAttributes = if (attributes) {
                        logAttributes
                    } else {
                        null
                    }
                )
            ),
            severity = LogSeverity.Info,
            message = message,
        )
    }

    private fun BenchmarkRule.Scope.verifyAndCleanup() {
        runWithMeasurementDisabled {
            assertEquals(TOTAL_LOG_COUNT, logSink.logsForNextBatch().size)
            logSink.flushBatch()
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun parameters(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val TOTAL_LOG_COUNT = 10
        private const val ATTRIBUTES_PER_LOG = 20
    }
}
