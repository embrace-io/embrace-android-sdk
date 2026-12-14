package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Red-team cases for [ThreadBlockageSpanCache] that no SDK test covers. Belongs beside ThreadBlockageServiceImplTest.
 *
 * Run: ./gradlew :embrace-android-instrumentation-anr:testReleaseUnitTest --tests "*ThreadBlockageSpanCacheRedTeamTest"
 */
internal class ThreadBlockageSpanCacheRedTeamTest {

    private val clock = FakeClock(100_000L)

    private fun completed(start: Long, end: Long = start + 2000) = ThreadBlockageInterval(startTime = start, endTime = end)

    @Test
    fun `C13 case 1 - an empty list after a populated cache empties it`() {
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val interval = completed(10)
        val first = cache.map(listOf(interval)).single()

        assertTrue(cache.map(emptyList()).isEmpty())

        // the cache no longer holds the interval, so it is mapped afresh
        assertNotEquals(first.spanId, cache.map(listOf(interval)).single().spanId)
    }

    @Test
    fun `C13 case 2 - two intervals with one start time give two spans with different ids`() {
        val cache = ThreadBlockageSpanCache(clock, Random(2))
        val done = completed(10)
        val inProgress = ThreadBlockageInterval(startTime = 10, lastKnownTime = 500)

        val spans = cache.map(listOf(done, inProgress))
        assertEquals(2, spans.size)
        assertEquals(done.endTime?.millisToNanos(), spans[0].endTimeNanos)
        assertEquals(clock.now().millisToNanos(), spans[1].endTimeNanos)
        assertNotEquals(spans[0].spanId, spans[1].spanId)

        // the stored one keeps its ids
        assertEquals(spans[0].spanId, cache.map(listOf(done)).single().spanId)
    }

    @Test
    fun `C13 case 3 - reordered intervals keep their own spans and a dropped one is forgotten`() {
        val cache = ThreadBlockageSpanCache(clock, Random(3))
        val a = completed(10)
        val b = completed(20)
        val c = completed(30)
        val first = cache.map(listOf(a, b, c))

        val second = cache.map(listOf(c, a))
        assertSame(first[2], second[0])
        assertSame(first[0], second[1])

        val third = cache.map(listOf(a, b, c))
        assertSame(first[0], third[0])
        assertNotEquals(first[1].spanId, third[1].spanId)
        assertSame(first[2], third[2])
    }

    @Test
    fun `C13 case 4 - start times of zero and below map`() {
        val cache = ThreadBlockageSpanCache(clock, Random(4))
        val spans = cache.map(listOf(completed(0, 5), completed(-5, -1)))
        assertEquals(0L, spans[0].startTimeNanos)
        assertEquals((-5L).millisToNanos(), spans[1].startTimeNanos)
        assertNotEquals(spans[0].spanId, spans[1].spanId)
    }

    @Test
    fun `C13 case 5 - a throwing mapper leaves the earlier cache contents in place`() {
        val fail = AtomicBoolean(false)
        val cache = ThreadBlockageSpanCache(clock, Random(5)) { interval, traceId, spanId ->
            if (fail.get()) {
                throw OutOfMemoryError("red team")
            }
            mapIntervalToSpan(interval, clock, traceId, spanId)
        }
        val a = completed(10)
        val first = cache.map(listOf(a)).single()

        fail.set(true)
        var thrown: Throwable? = null
        try {
            cache.map(listOf(a, completed(20)))
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is OutOfMemoryError)

        fail.set(false)
        assertSame(first, cache.map(listOf(a)).single())
    }

    @Test
    fun `C13 case 18 - an in-progress interval is remapped with the current end time and keeps its ids`() {
        val cache = ThreadBlockageSpanCache(clock, Random(6))
        clock.setCurrentTime(5000)
        val first = cache.map(listOf(ThreadBlockageInterval(startTime = 1000, lastKnownTime = clock.now()))).single()
        clock.setCurrentTime(9000)
        val second = cache.map(listOf(ThreadBlockageInterval(startTime = 1000, lastKnownTime = clock.now()))).single()

        assertEquals(5000L.millisToNanos(), first.endTimeNanos)
        assertEquals(9000L.millisToNanos(), second.endTimeNanos)
        assertEquals(first.spanId, second.spanId)
        assertEquals(first.traceId, second.traceId)
    }

    @Test
    fun `C13 cases 11 and 12 - concurrent map and clear return one span per interval in order`() {
        val cache = ThreadBlockageSpanCache(clock, Random(7))
        val intervals = (1..100).map { completed(it * 10L) }
        val errors = AtomicInteger()
        val start = CountDownLatch(1)
        val threads = (0 until 4).map { n ->
            thread {
                start.await()
                repeat(5_000) {
                    try {
                        if (n == 0) {
                            cache.clear()
                        } else {
                            val spans = cache.map(intervals)
                            val ordered = spans.indices.all { spans[it].startTimeNanos == intervals[it].startTime.millisToNanos() }
                            if (spans.size != 100 || !ordered || spans.map { it.spanId }.toSet().size != 100) {
                                errors.incrementAndGet()
                            }
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    }
                }
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(0, errors.get())
    }
}
