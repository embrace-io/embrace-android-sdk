package io.embrace.android.embracesdk.internal.vitals.util

/**
 * Counts of values by bucket, as cumulative totals: `end - start` gives the counts for the period between two histograms.
 */
@JvmInline
internal value class Histogram private constructor(
    /**
     * The edges of this `Histogram` in ascending order, then their counts in the same order: `[edge, edge, ..., count, count, ...]`.
     * The count of the edge at `i` is at `i + size / 2`.
     */
    private val buckets: LongArray,
) {

    /**
     * Whether every bucket's count is zero.
     */
    val isEmpty: Boolean
        get() {
            for (i in buckets.size / 2 until buckets.size) {
                if (buckets[i] != 0L) {
                    return false
                }
            }
            return true
        }

    /**
     * Counts [value] in the first bucket whose edge it doesn't exceed.
     */
    fun record(value: Long) {
        val half = buckets.size / 2
        for (i in 0 until half) {
            if (value <= buckets[i]) {
                buckets[half + i]++
                return
            }
        }
    }

    fun copy(): Histogram = Histogram(buckets.copyOf())

    /**
     * This histogram's buckets, each with [other]'s count for the bucket of the same edge taken off. A bucket [other] doesn't have
     * keeps its count, so histograms that don't line up give a result rather than an error.
     */
    operator fun minus(other: Histogram): Histogram {
        val result = buckets.copyOf()
        val half = result.size / 2
        val others = other.buckets
        val othersHalf = others.size / 2
        var j = 0
        for (i in 0 until half) {
            // both are in ascending order of edge, so each of other's edges is passed at most once
            while (j < othersHalf && others[j] < result[i]) {
                j++
            }
            if (j < othersHalf && others[j] == result[i]) {
                result[half + i] -= others[othersHalf + j]
            }
        }
        return Histogram(result)
    }

    override fun toString(): String = buildString {
        val half = buckets.size / 2
        for (i in half until buckets.size) {
            if (i > half) {
                append(',')
            }
            append(buckets[i])
        }
    }

    companion object {
        /**
         * An empty histogram with a bucket up to each of [edges], and a last bucket for the values past them all. The `edges` *must*
         * be in ascending order, and should omit a `Long.MAX_VALUE` edge (this is added automatically).
         */
        fun ofEdges(vararg edges: Long): Histogram {
            val buckets = LongArray((edges.size + 1) * 2)
            edges.copyInto(buckets)
            buckets[edges.size] = Long.MAX_VALUE
            return Histogram(buckets)
        }
    }
}
