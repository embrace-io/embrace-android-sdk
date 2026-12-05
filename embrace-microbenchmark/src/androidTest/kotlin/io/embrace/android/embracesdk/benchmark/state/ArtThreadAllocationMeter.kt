package io.embrace.android.embracesdk.benchmark.state

import android.os.Debug

/**
 * Counts the objects the calling thread has allocated, from the runtime's own count for the thread, which runs only between
 * [Debug.startAllocCounting] and [Debug.stopAllocCounting].
 */
@Suppress("DEPRECATION")
internal object ArtThreadAllocationMeter : ThreadAllocationMeter {

    override val unit: String = "objects"

    override fun allocatedSoFar(): Long = Debug.getThreadAllocCount().toLong()
}
