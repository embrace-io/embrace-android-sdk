package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Allocations for reporting one change of a state, after [history] changes already made in the session part, with the
 * journal's worker held so that only the reporting thread's work is counted.
 *
 * The new way is measured under its real limits and with them lifted; the old way with its limits lifted. The recording is
 * started over every few iterations so that the history stays where the benchmark says.
 */
@RunWith(Parameterized::class)
class StateReportingBenchmarks(
    private val mode: String,
    private val stateCount: Int,
    private val history: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var rig: StateRig
    private lateinit var rebuilds: Rebuilds

    @Before
    fun setup() {
        rig = StateRig(StateMode.valueOf(mode), stateCount, WorkerKind.HELD, scratchDir("reporting"))
        rebuilds = Rebuilds(iterationsPerRebuild(history)) {
            rig.resetState()
            repeat(history) { rig.change() }
        }
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun reportOneChange() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled { rebuilds.ifDue() }
            rig.change()
        }
        check()
    }

    private fun check() {
        if (rig.mode.isNew) {
            val seq = rig.recorder.current().seq
            assertTrue("recorder numbered only $seq changes", seq >= history)
        } else {
            val events = rig.stateSpan(rig.lastChanged).snapshot()?.events?.size ?: 0
            assertTrue("span holds only $events events", events >= history / stateCount)
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1}-states-after-{2}")
        fun parameters(): List<Array<Any>> = listOf("NEW", "NEW_UNCAPPED", "OLD").flatMap { mode ->
            listOf(3, 10).flatMap { states ->
                listOf(50, 500, 1_500, 5_000).map { arrayOf<Any>(mode, states, it) }
            }
        }
    }
}
