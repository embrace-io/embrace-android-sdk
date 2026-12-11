package io.embrace.android.embracesdk.internal.vitals.util

import org.junit.Assert.assertEquals
import org.junit.Test

internal class HistogramTest {

    @Test
    fun `a copy doesn't see later records, so the difference is what was recorded between`() {
        val histogram = Histogram.ofEdges(100L, 500L)
        histogram.record(50L)
        val start = histogram.copy()

        histogram.record(50L)
        histogram.record(300L)

        assertEquals("1,0,0", start.toString())
        assertEquals("1,1,0", (histogram - start).toString())
    }

    @Test
    fun `histograms that don't line up subtract only the buckets they share`() {
        val wide = Histogram.ofEdges(100L, 500L, 1_000L).apply { listOf(50L, 300L, 800L, 2_000L).forEach(::record) }
        val narrow = Histogram.ofEdges(500L).apply { listOf(300L, 2_000L).forEach(::record) }

        // the 500 and last buckets are shared; 100 and 1000 are only in wide
        assertEquals("1,0,1,0", (wide - narrow).toString())
        // and the other way round, narrow's buckets less wide's of the same edge, which it shares both of
        assertEquals("0,0", (narrow - wide).toString())
        assertEquals("nothing to take off", "1,1,1,1", (wide - Histogram.ofEdges()).toString())
    }
}
