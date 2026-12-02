package io.embrace.android.embracesdk.benchmark.state

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * One log through the SDK's real logging path with states captured. v1 adds an attribute for each state from every data source's
 * current value; v2 adds the current snapshot's packed text and number to Embrace's copy, and the plain attributes to the record
 * where the app has an exporter of its own. The packed text is made once for each snapshot, so the first log after a change
 * pays for it and later ones do not.
 */
@RunWith(Parameterized::class)
class StateLogStampBenchmarks(
    private val stateCount: Int,
    private val version: StateVersion,
    private val appExporter: Boolean,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: StateBenchmarkHarness
    private val schemaType = SchemaType.Log(TelemetryAttributes())

    @Before
    fun setup() {
        harness = StateBenchmarkHarness(stateCount, version, appLogExporter = if (appExporter) DiscardingLogRecordExporter() else null)
        harness.start()
        harness.reportChanges(stateCount)
        // the first log builds the logger and its pipeline, which neither scenario should pay for
        emitLog()
        harness.discardCompletedTelemetry()
    }

    @After
    fun teardown() {
        harness.close()
    }

    @Test
    fun logWithUnchangedStates() {
        measureLogs(changeBeforeEach = false)
    }

    @Test
    fun logRightAfterStateChange() {
        measureLogs(changeBeforeEach = true)
    }

    private fun measureLogs(changeBeforeEach: Boolean) {
        var sinceDrain = 0
        benchmarkRule.measureRepeated {
            if (changeBeforeEach) {
                runWithMeasurementDisabled { harness.reportChange() }
            }
            emitLog()
            if (++sinceDrain == LOGS_BEFORE_DRAIN) {
                runWithMeasurementDisabled {
                    harness.discardCompletedTelemetry()
                    sinceDrain = 0
                }
            }
        }
    }

    private fun emitLog() {
        harness.telemetry.destination.addLog(schemaType = schemaType, severity = LogSeverity.INFO, message = LOG_MESSAGE)
    }

    companion object {
        private const val LOG_MESSAGE = "checkout finished"
        private const val LOGS_BEFORE_DRAIN = 25

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states-{1}-app-exporter-{2}")
        fun parameters(): List<Array<Any>> = StateBenchmarkSetup.stateCounts.flatMap { stateCount ->
            StateBenchmarkSetup.versions.flatMap { version ->
                listOf(false, true).map { appExporter -> arrayOf<Any>(stateCount, version, appExporter) }
            }
        }
    }
}
