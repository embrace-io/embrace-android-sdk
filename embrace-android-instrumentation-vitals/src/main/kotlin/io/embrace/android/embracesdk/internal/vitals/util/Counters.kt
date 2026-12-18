package io.embrace.android.embracesdk.internal.vitals.util

/**
 * Counts by index that can't be changed, either a copy of [MutableCounters] or the difference between one and a copy.
 */
@JvmInline
internal value class Counters(private val values: LongArray) {

    /**
     * How many counts there are.
     */
    val size: Int get() = values.size

    operator fun get(index: Int): Long = values[index]

    /**
     * Whether every count from [fromIndex] up to, but not including, [toIndex] is 0.
     */
    fun allZero(fromIndex: Int, toIndex: Int): Boolean {
        for (i in fromIndex until toIndex) {
            if (values[i] != 0L) {
                return false
            }
        }
        return true
    }

    /**
     * The counts from [fromIndex] up to, but not including, [toIndex], comma-delimited.
     */
    fun joinToString(fromIndex: Int, toIndex: Int): String = buildString {
        for (i in fromIndex until toIndex) {
            if (i > fromIndex) {
                append(',')
            }
            append(values[i])
        }
    }
}

/**
 * Cumulative counts by index. [copy] takes them at one point in time, and [minus] gives what was added since.
 */
@JvmInline
internal value class MutableCounters private constructor(private val values: LongArray) {

    /**
     * [size] counts, all 0.
     */
    constructor(size: Int) : this(LongArray(size))

    operator fun get(index: Int): Long = values[index]

    fun add(index: Int, delta: Long) {
        values[index] += delta
    }

    /**
     * The counts now, which later additions don't change.
     */
    fun copy(): Counters = Counters(values.copyOf())

    /**
     * The counts added since [start] was copied. A count that [start] doesn't have keeps its whole value, so counters that don't line up
     * give a result rather than an error.
     */
    operator fun minus(start: Counters): Counters {
        val result = values.copyOf()
        for (i in 0 until minOf(result.size, start.size)) {
            result[i] -= start[i]
        }
        return Counters(result)
    }
}
