package io.embrace.android.embracesdk.benchmark.state

import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Counts the objects each operation of state capture allocates on its own thread, v2 beside v1, on a device or an emulator. The
 * figures go to logcat under [TAG] and to the instrumentation's status.
 */
@RunWith(AndroidJUnit4::class)
class StateAllocationBenchmarks {

    @Suppress("DEPRECATION")
    @Test
    fun countAllocationsOfStateCapture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = File(instrumentation.targetContext.cacheDir, "state-benchmarks")
        Debug.startAllocCounting()
        val measurements = try {
            StateBenchmarkScenarios(ArtThreadAllocationMeter, dir).run()
        } finally {
            Debug.stopAllocCounting()
            dir.deleteRecursively()
        }
        measurements.forEach { Log.i(TAG, it.toString()) }
        instrumentation.sendStatus(0, Bundle().apply { putString(TAG, measurements.joinToString("\n")) })
        assertTrue(measurements.isNotEmpty())
    }

    private companion object {
        const val TAG = "StateBenchmarks"
    }
}
