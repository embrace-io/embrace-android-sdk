package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

internal class ThreadBlockageSpanCacheTest {

    private val cache = ThreadBlockageSpanCache(FakeClock(), Random.Default)

    @Test
    fun `clear during a map read waits and then drops the mapped spans`() {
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
        val fresh = cache.map { listOf(reused) }.single().second
        assertNotEquals(staleSpan.spanId, fresh.spanId)
    }

    @Test
    fun `same interval instance reuses its span`() {
        val interval = ThreadBlockageInterval(startTime = 1000, endTime = 2000)
        val first = cache.map { listOf(interval) }.single().second
        val second = cache.map { listOf(interval) }.single().second
        assertEquals(first.spanId, second.spanId)
    }
}
