package io.embrace.android.embracesdk.benchmark.state

/**
 * Reads what the calling thread has allocated so far, in [unit], so that a benchmark counts what an operation allocates on the
 * thread that runs it and nothing another thread allocates meanwhile.
 */
interface ThreadAllocationMeter {

    /** What the count is of: objects on Android, bytes on the JVM. */
    val unit: String

    fun allocatedSoFar(): Long
}
