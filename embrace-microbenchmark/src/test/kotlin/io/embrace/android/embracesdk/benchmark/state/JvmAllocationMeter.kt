package io.embrace.android.embracesdk.benchmark.state

import java.lang.management.ManagementFactory

/**
 * Reads the calling thread's allocations from the JVM, which counts their bytes and not their number.
 */
internal class JvmAllocationMeter : AllocationMeter {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    override fun allocatedObjects(): Long = -1

    override fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)
}
