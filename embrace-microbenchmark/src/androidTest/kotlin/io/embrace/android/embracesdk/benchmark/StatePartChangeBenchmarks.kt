package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Allocations for a session part change, on the thread that makes it, after every state changed [changesPerState] times in
 * the part that is ending. The new way hands the recorder the next part's journal, whose worker is held; the old way ends
 * every state's span and starts the next part's.
 */
@RunWith(Parameterized::class)
class StatePartChangeBenchmarks(
    private val mode: String,
    private val stateCount: Int,
    private val changesPerState: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var rig: StateRig

    @Before
    fun setup() {
        rig = StateRig(StateMode.valueOf(mode), stateCount, WorkerKind.HELD, scratchDir("part-change"))
        rig.resetState()
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun changePart() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                rig.changeEach(changesPerState)
                rig.releaseEndedSpans()
            }
            rig.partChange()
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1}-states-{2}-changes-each")
        fun parameters(): List<Array<Any>> = listOf("NEW", "OLD").flatMap { mode ->
            listOf(3, 10).flatMap { states -> listOf(0, 5).map { arrayOf<Any>(mode, states, it) } }
        }
    }
}
