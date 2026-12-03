package io.embrace.android.embracesdk.benchmark.state

import android.os.Debug

/**
 * Reads the calling thread's allocations from the Android runtime, which counts both their number and their bytes
 * once counting has been turned on.
 */
@Suppress("DEPRECATION")
internal class ArtAllocationMeter : AllocationMeter {

    init {
        Debug.startAllocCounting()
    }

    override fun allocatedObjects(): Long = Debug.getThreadAllocCount().toLong()

    override fun allocatedBytes(): Long = Debug.getThreadAllocSize().toLong()
}
