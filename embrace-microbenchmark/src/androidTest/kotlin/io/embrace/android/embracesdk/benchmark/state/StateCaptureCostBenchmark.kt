package io.embrace.android.embracesdk.benchmark.state

import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Measures, on the Android runtime, what the thread that does each operation of state capture allocates, both ways of
 * capturing states, and reports each figure. It measures no time, so it means the same on an emulator as on a device.
 */
@RunWith(AndroidJUnit4::class)
internal class StateCaptureCostBenchmark {

    @Test
    fun measureStateCapture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val scratchDir = File(instrumentation.targetContext.cacheDir, "state-benchmarks").apply {
            deleteRecursively()
            mkdirs()
        }
        // two runs, so run-to-run noise can be read next to each figure
        repeat(RUNS) { run ->
            StateBenchmarkScenarios(ArtAllocationMeter(), File(scratchDir, "run-$run")).runAll().forEach { measurement ->
                val line = with(measurement) {
                    "run=$run scenario=$scenario mode=$mode states=$stateCount objects=$objectsPerOperation " +
                        "allocated=$bytesAllocatedPerOperation written=$bytesWrittenPerOperation"
                }
                Log.i(TAG, line)
                instrumentation.sendStatus(0, Bundle().apply { putString(RESULT_KEY, line) })
            }
        }
        assertTrue(scratchDir.deleteRecursively())
    }

    private companion object {
        const val TAG = "StateCaptureCost"
        const val RESULT_KEY = "state_capture_cost"
        const val RUNS = 2
    }
}
