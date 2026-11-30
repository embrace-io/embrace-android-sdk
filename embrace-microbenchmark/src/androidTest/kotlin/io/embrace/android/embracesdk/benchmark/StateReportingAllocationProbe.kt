package io.embrace.android.embracesdk.benchmark

import android.os.Debug
import android.util.Log
import org.junit.Test

/**
 * Not a benchmark: counts the allocations of reporting one change on the reporting thread alone, and in the whole process
 * as the benchmarks count them, after a long and a short history with the journal's worker held. It shows whether a
 * difference between the two histories is the report's own work or work of other threads that falls in the measured
 * window. The counts are written to the log under [TAG].
 */
@Suppress("DEPRECATION")
class StateReportingAllocationProbe {

    @Test
    fun reportingThreadAndProcessCounts() {
        listOf(StateMode.NEW_UNCAPPED, StateMode.NEW).forEach { mode ->
            listOf(3, 10).forEach { states ->
                listOf(500, 5_000).forEach { history -> probe(mode, states, history) }
            }
        }
    }

    private fun probe(mode: StateMode, states: Int, history: Int) {
        val thread = ArrayList<Int>()
        val process = ArrayList<Int>()
        StateRig(mode, states, WorkerKind.HELD, scratchDir("probe")).use { rig ->
            repeat(ROUNDS) {
                rig.resetState()
                repeat(history) { rig.change() }
                Debug.startAllocCounting()
                repeat(CHANGES_PER_ROUND) {
                    Debug.resetThreadAllocCount()
                    Debug.resetGlobalAllocCount()
                    rig.change()
                    thread.add(Debug.getThreadAllocCount())
                    process.add(Debug.getGlobalAllocCount())
                }
                Debug.stopAllocCounting()
            }
        }
        Log.i(TAG, "$mode states=$states history=$history thread=${summary(thread)} process=${summary(process)}")
    }

    private fun summary(counts: List<Int>): String {
        val sorted = counts.sorted()
        val median = sorted[sorted.size / 2]
        val distinct = sorted.groupingBy { it }.eachCount().entries.joinToString(",") { "${it.key}x${it.value}" }
        return "median=$median mean=${"%.2f".format(sorted.average())} counts=[$distinct]"
    }

    private companion object {
        const val TAG = "StateAllocProbe"
        const val ROUNDS = 20
        const val CHANGES_PER_ROUND = 50
    }
}
