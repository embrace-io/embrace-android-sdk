package io.embrace.android.embracesdk.internal.vitals.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class CountersTest {

    @Test
    fun `a copy doesn't see later additions, so the difference is what was added between`() {
        val counters = MutableCounters(SIZE)
        counters.add(FIRST, 1L)
        val start = counters.copy()

        counters.add(FIRST, 1L)
        counters.add(LAST, 5L)

        assertEquals("1,0,0", start.joinToString(FIRST, SIZE))
        assertEquals("1,0,5", (counters - start).joinToString(FIRST, SIZE))
    }

    @Test
    fun `counters that don't line up subtract only the counts they share`() {
        val longer = MutableCounters(SIZE)
        longer.add(FIRST, 3L)
        longer.add(LAST, 4L)
        val shorter = MutableCounters(SHORTER_SIZE)
        shorter.add(FIRST, 3L)

        // the first count is shared; the last is only in the longer, so it keeps its whole value
        assertEquals("0,0,4", (longer - shorter.copy()).joinToString(FIRST, SIZE))
        // and has nothing to take off the shorter
        assertEquals("0,0", (shorter - longer.copy()).joinToString(FIRST, SHORTER_SIZE))
    }

    @Test
    fun `a range reads only its own counts`() {
        val counters = MutableCounters(SIZE)
        counters.add(LAST, 5L)
        val copy = counters.copy()

        assertTrue(copy.allZero(FIRST, LAST))
        assertFalse(copy.allZero(FIRST, SIZE))
        assertEquals("0,5", copy.joinToString(SECOND, SIZE))
    }

    private companion object {
        const val SIZE = 3
        const val SHORTER_SIZE = 2
        const val FIRST = 0
        const val SECOND = 1
        const val LAST = 2
    }
}
