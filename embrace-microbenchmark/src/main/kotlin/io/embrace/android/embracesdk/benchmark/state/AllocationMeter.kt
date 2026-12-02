package io.embrace.android.embracesdk.benchmark.state

/**
 * Measures what a block allocates on the calling thread.
 */
fun interface AllocationMeter {
    fun measure(block: () -> Unit): Allocations
}
