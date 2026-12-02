package io.embrace.android.embracesdk.benchmark.state

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * One state change reported in a part that already holds a given number of changes. v1 adds an event to the state's span; v2
 * numbers the change and hands its record to a journal that keeps nothing, so only the reporting thread's work is measured.
 */
@RunWith(Parameterized::class)
class StateReportingBenchmarks(
    private val stateCount: Int,
    private val version: StateVersion,
    private val priorChanges: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: StateBenchmarkHarness

    @Before
    fun setup() {
        harness = StateBenchmarkHarness(stateCount, version)
        harness.start()
        harness.reportChanges(priorChanges)
    }

    @After
    fun teardown() {
        harness.close()
    }

    @Test
    fun reportOneChange() {
        val restartEvery = StateBenchmarkSetup.changesBeforeRestart(priorChanges)
        var sinceRestart = 0
        benchmarkRule.measureRepeated {
            harness.reportChange()
            if (++sinceRestart == restartEvery) {
                runWithMeasurementDisabled {
                    harness.restartPart()
                    harness.discardCompletedTelemetry()
                    harness.reportChanges(priorChanges)
                    sinceRestart = 0
                }
            }
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states-{1}-after-{2}")
        fun parameters(): List<Array<Any>> = StateBenchmarkSetup.stateCounts.flatMap { stateCount ->
            StateBenchmarkSetup.versions.flatMap { version ->
                StateBenchmarkSetup.priorChangeCounts.map { priorChanges -> arrayOf<Any>(stateCount, version, priorChanges) }
            }
        }
    }
}
