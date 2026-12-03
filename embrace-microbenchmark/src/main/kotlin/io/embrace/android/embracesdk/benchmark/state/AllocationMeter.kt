package io.embrace.android.embracesdk.benchmark.state

/**
 * Reads what the calling thread alone has allocated so far, which is how the cost of an operation is told apart from
 * what other threads did meanwhile. Each runtime has its own way to read it.
 */
internal interface AllocationMeter {

    /** The number of objects the calling thread has allocated, or -1 where the runtime does not count them. */
    fun allocatedObjects(): Long

    /** The bytes the calling thread has allocated. */
    fun allocatedBytes(): Long
}
