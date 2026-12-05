package io.embrace.android.embracesdk.benchmark.state

import android.os.Debug

/**
 * Counts the objects the calling thread itself allocates around an operation. A count for the whole process would
 * take in what every other thread allocates meanwhile, such as the journal's writer thread.
 */
@Suppress("DEPRECATION")
internal class ThreadAllocations {

    init {
        Debug.startAllocCounting()
    }

    /**
     * The number of objects this thread has allocated since counting began.
     */
    fun count(): Int = Debug.getThreadAllocCount()

    /**
     * How many objects this thread allocates for one [operation], averaged over [operations] of them.
     */
    inline fun perOperation(operations: Int, operation: (Int) -> Unit): Double {
        val before = count()
        for (index in 0 until operations) {
            operation(index)
        }
        return (count() - before).toDouble() / operations
    }
}
