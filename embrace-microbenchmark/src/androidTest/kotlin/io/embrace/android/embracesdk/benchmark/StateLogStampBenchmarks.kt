package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Allocations for making one log, whole, with [stateCount] states, so that the count includes the stamp.
 *
 * The new way stamps one packed string for Embrace's payload and, only when the app has a log exporter, one attribute for
 * each state for the app's exporters; the old way adds one attribute for each state to every log, built from the data sources
 * as the SDK builds them. With no state at all, a log is the baseline both ways share.
 *
 * [afterChange] selects the log emitted right after a value changes; otherwise the stamp is already cached.
 */
@RunWith(Parameterized::class)
class StateLogStampBenchmarks(
    private val mode: String,
    private val stateCount: Int,
    private val appExporter: Boolean,
    private val afterChange: Boolean,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var rig: StateRig
    private val schema = SchemaType.Log(TelemetryAttributes())

    @Before
    fun setup() {
        rig = StateRig(
            StateMode.valueOf(mode),
            stateCount,
            WorkerKind.HELD,
            scratchDir("log"),
            recordLogs = true,
            appExporter = appExporter,
        )
        rig.resetState()
        // the first log builds what later logs reuse
        if (stateCount > 0) {
            rig.change()
        }
        log()
        rig.harness.logSink.flushBatch()
    }

    @After
    fun tearDown() = rig.close()

    private fun log() {
        rig.harness.destination.addLog(schema, LogSeverity.INFO, "user reached the checkout screen")
    }

    @Test
    fun makeLog() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                if (afterChange && stateCount > 0) {
                    rig.change()
                }
            }
            log()
            runWithMeasurementDisabled {
                assertEquals(1, rig.harness.logSink.logsForNextBatch().size)
                rig.harness.logSink.flushBatch()
            }
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1}-states-exporter-{2}-after-change-{3}")
        fun parameters(): List<Array<Any>> {
            val stated = listOf("NEW", "OLD").flatMap { mode ->
                listOf(3, 10).flatMap { states ->
                    listOf(false, true).flatMap { exporter ->
                        listOf(false, true).map { arrayOf<Any>(mode, states, exporter, it) }
                    }
                }
            }
            val baselines = listOf(false, true).map { arrayOf<Any>("NEW", 0, it, false) }
            return baselines + stated
        }
    }
}
