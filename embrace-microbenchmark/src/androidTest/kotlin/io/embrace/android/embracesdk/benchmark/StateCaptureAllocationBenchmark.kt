package io.embrace.android.embracesdk.benchmark

import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.embrace.android.embracesdk.benchmark.state.AllocationMeter
import io.embrace.android.embracesdk.benchmark.state.Allocations
import io.embrace.android.embracesdk.benchmark.state.StateCaptureScenarios
import io.embrace.android.embracesdk.benchmark.state.StateMeasurement
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Counts what each state capture operation allocates on the thread that runs it, on the real Android runtime. Counts and
 * bytes do not depend on how fast the device is, so an emulator gives them as well as a phone would. Nothing is timed.
 *
 * Each figure is printed to logcat under [TAG] and reported as an instrumentation status.
 */
@RunWith(AndroidJUnit4::class)
class StateCaptureAllocationBenchmark {

    @Test
    fun measureAllocations() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val workDir = File(instrumentation.targetContext.cacheDir, "state-capture-benchmark").apply {
            deleteRecursively()
            mkdirs()
        }
        Log.i(TAG, StateMeasurement.HEADER)
        var index = 0
        val results = StateCaptureScenarios(ThreadAllocationMeter, workDir) { result ->
            // reported as each one is taken, so a run that is cut short still leaves what it measured
            Log.i(TAG, result.toRow())
            instrumentation.sendStatus(0, Bundle().apply { putString("state_capture_${index++}", result.toRow()) })
        }.runAll()
        assertTrue(results.isNotEmpty())
        workDir.deleteRecursively()
    }

    /**
     * Reads the runtime's own count of the objects and bytes the current thread has allocated.
     */
    @Suppress("DEPRECATION")
    private object ThreadAllocationMeter : AllocationMeter {
        override fun measure(block: () -> Unit): Allocations {
            Debug.startAllocCounting()
            val countBefore = Debug.getThreadAllocCount()
            val bytesBefore = Debug.getThreadAllocSize()
            block()
            val count = Debug.getThreadAllocCount() - countBefore
            val bytes = Debug.getThreadAllocSize() - bytesBefore
            return Allocations(count.toLong(), bytes.toLong())
        }
    }

    private companion object {
        const val TAG = "StateCaptureBenchmark"
    }
}
