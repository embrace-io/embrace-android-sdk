package io.embrace.android.embracesdk.benchmark.state

import java.lang.management.ManagementFactory

/**
 * Counts the bytes the calling thread has allocated, from the JVM's own count for the thread.
 */
internal object JvmThreadAllocationMeter : ThreadAllocationMeter {

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    override val unit: String = "bytes"

    override fun allocatedSoFar(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)
}
