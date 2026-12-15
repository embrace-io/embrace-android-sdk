package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

internal class ThreadBlockageSpanCacheTest {

    private val clock = FakeClock(100_000L)

    private fun completed(start: Long, end: Long = start + 2000) = ThreadBlockageInterval(startTime = start, endTime = end)

    private fun ThreadBlockageSpanCache.spans(intervals: List<ThreadBlockageInterval>) = map { intervals }.map { it.second }

    @Test
    fun `spans are reused by start time and dropped intervals are forgotten`() {
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val a = completed(-5, -1)
        val b = completed(0, 5)
        val c = completed(30)
        val first = cache.spans(listOf(a, b, c))
        assertEquals((-5L).millisToNanos(), first[0].startTimeNanos)
        assertEquals(0L, first[1].startTimeNanos)
        assertEquals(3, first.map { it.spanId }.toSet().size)

        val reordered = cache.spans(listOf(c, a))
        assertSame(first[2], reordered[0])
        assertSame(first[0], reordered[1])

        val restored = cache.spans(listOf(a, b, c))
        assertSame(first[0], restored[0])
        assertNotEquals(first[1].spanId, restored[1].spanId)
        assertSame(first[2], restored[2])

        assertTrue(cache.spans(emptyList()).isEmpty())
        assertNotEquals(first[0].spanId, cache.spans(listOf(a)).single().spanId)
    }

    @Test
    fun `a second interval with the same start time gets fresh ids and is not stored`() {
        val cache = ThreadBlockageSpanCache(clock, Random(2))
        val done = completed(10)
        val inProgress = ThreadBlockageInterval(startTime = 10, lastKnownTime = 500)

        val spans = cache.spans(listOf(done, inProgress))
        assertEquals(2, spans.size)
        assertEquals(done.endTime?.millisToNanos(), spans[0].endTimeNanos)
        assertEquals(clock.now().millisToNanos(), spans[1].endTimeNanos)
        assertNotEquals(spans[0].spanId, spans[1].spanId)
        assertSame(spans[0], cache.spans(listOf(done)).single())
    }

    @Test
    fun `a throwing mapper leaves the cache unchanged`() {
        val fail = AtomicBoolean(false)
        val cache = ThreadBlockageSpanCache(clock, Random(5)) { interval, traceId, spanId ->
            if (fail.get()) {
                throw OutOfMemoryError()
            }
            mapIntervalToSpan(interval, clock, traceId, spanId)
        }
        val a = completed(10)
        val first = cache.spans(listOf(a)).single()

        fail.set(true)
        assertThrows(OutOfMemoryError::class.java) { cache.spans(listOf(a, completed(20))) }

        fail.set(false)
        assertSame(first, cache.spans(listOf(a)).single())
    }

    @Test
    fun `an in-progress interval is remapped with the current end time and keeps its ids`() {
        val cache = ThreadBlockageSpanCache(clock, Random(6))
        clock.setCurrentTime(5000)
        val first = cache.spans(listOf(ThreadBlockageInterval(startTime = 1000, lastKnownTime = clock.now()))).single()
        clock.setCurrentTime(9000)
        val second = cache.spans(listOf(ThreadBlockageInterval(startTime = 1000, lastKnownTime = clock.now()))).single()

        assertEquals(5000L.millisToNanos(), first.endTimeNanos)
        assertEquals(9000L.millisToNanos(), second.endTimeNanos)
        assertEquals(first.spanId, second.spanId)
        assertEquals(first.traceId, second.traceId)
    }

    @Test
    fun `concurrent map and clear return one span per interval in order`() {
        val cache = ThreadBlockageSpanCache(clock, Random(7))
        val intervals = (1..100).map { completed(it * 10L) }
        val errors = AtomicInteger()
        val start = CountDownLatch(1)
        val threads = (0 until 4).map { n ->
            thread {
                start.await()
                repeat(1000) {
                    try {
                        if (n == 0) {
                            cache.clear {}
                        } else {
                            val spans = cache.spans(intervals)
                            val ordered = spans.indices.all {
                                spans[it].startTimeNanos == intervals[it].startTime.millisToNanos()
                            }
                            if (spans.size != intervals.size || !ordered || spans.map { it.spanId }.toSet().size != intervals.size) {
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

    @Test
    fun `clear during a map read waits and then drops the mapped spans`() {
        val cache = ThreadBlockageSpanCache(clock, Random.Default)
        val stale = ThreadBlockageInterval(startTime = 1000, endTime = 2000)
        val sourceReset = AtomicBoolean(false)
        lateinit var clearer: Thread

        val staleSpan = cache.map {
            clearer = Thread { cache.clear { sourceReset.set(true) } }.apply { start() }
            while (clearer.state != Thread.State.BLOCKED) {
                Thread.yield()
            }
            listOf(stale)
        }.single().second
        clearer.join(1000)
        assertTrue(sourceReset.get())

        val reused = ThreadBlockageInterval(startTime = 1000, endTime = 3000)
        val fresh = cache.spans(listOf(reused)).single()
        assertNotEquals(staleSpan.spanId, fresh.spanId)
    }

    @Test
    fun `same interval instance reuses its span`() {
        val cache = ThreadBlockageSpanCache(clock, Random.Default)
        val interval = ThreadBlockageInterval(startTime = 1000, endTime = 2000)
        val first = cache.spans(listOf(interval)).single()
        val second = cache.spans(listOf(interval)).single()
        assertEquals(first.spanId, second.spanId)
    }
}
