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
 * Allocations for reporting one change on the reporting thread, from a clean start of the part, with the journal's worker
 * either held by a task that never finishes or idle and free to run. A free worker is waited for between iterations, so every
 * measured change finds it idle. The recorder's limits are lifted, so every change is a record handed to the journal.
 */
@RunWith(Parameterized::class)
class StateWorkerBenchmarks(
    private val workerKind: String,
    private val stateCount: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var rig: StateRig
    private lateinit var rebuilds: Rebuilds

    @Before
    fun setup() {
        rig = StateRig(StateMode.NEW_UNCAPPED, stateCount, WorkerKind.valueOf(workerKind), scratchDir("worker"))
        rebuilds = Rebuilds(REBUILD_EVERY) { rig.resetState() }
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun reportOneChange() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                rig.awaitJournalIdle()
                rebuilds.ifDue()
            }
            rig.change()
        }
        rig.awaitJournalIdle()
        assertTrue("journal stopped", !rig.writer.isStopped)
    }

    companion object {
        private const val REBUILD_EVERY = 20

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-worker-{1}-states")
        fun parameters(): List<Array<Any>> = listOf("HELD", "FREE").flatMap { kind ->
            listOf(3, 10).map { arrayOf<Any>(kind, it) }
        }
    }
}
