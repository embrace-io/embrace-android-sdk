package io.embrace.android.embracesdk.internal.vitals.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class MaxBufferTest {

    // an inline class cannot be lateinit; JUnit creates a new test instance, and so a new buffer, for each test
    private val buffer = MaxBuffer()

    @Test
    fun `take max covers only the samples after the stamp`() {
        val initial = buffer.stamp()
        buffer.sample(500)
        buffer.sample(30)
        val first = buffer.stamp()
        buffer.sample(10)
        val second = buffer.stamp()
        buffer.sample(20)
        buffer.sample(0)
        buffer.sample(-5)
        val unsampled = buffer.stamp()

        assertEquals(500, buffer.takeMax(initial))
        assertEquals(20, buffer.takeMax(first))
        assertEquals(20, buffer.takeMax(second))
        assertEquals(0, buffer.takeMax(unsampled))

        val last = buffer.stamp()
        buffer.sample(Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, buffer.takeMax(last))
    }

    @Test
    fun `reading a stamp frees its slot, so the stamp is read once and a long-held stamp is never evicted`() {
        val held = buffer.stamp()
        buffer.sample(300)
        repeat(100) {
            val stamp = buffer.stamp()
            buffer.sample(it)
            assertEquals(it, buffer.takeMax(stamp))
            assertEquals(-1, buffer.takeMax(stamp))
        }
        assertEquals(300, buffer.takeMax(held))
        assertEquals(-1, buffer.takeMax(held))
    }

    @Test
    fun `stamps of the same generation are read independently`() {
        val first = buffer.stamp()
        val second = buffer.stamp()
        assertEquals(first, second)
        buffer.sample(5)

        assertEquals(5, buffer.takeMax(first))
        assertEquals(5, buffer.takeMax(second))
        assertEquals(-1, buffer.takeMax(second))
    }

    @Test
    fun `stamps that were never issued or have been evicted are invalid`() {
        assertEquals(-1, buffer.takeMax(0))
        assertEquals(-1, buffer.takeMax(-1))
        assertEquals(-1, buffer.takeMax(0xffffffffL))

        val stamps = (1..7).map {
            buffer.sample(it)
            buffer.stamp()
        }
        buffer.sample(8)
        val eighth = buffer.stamp()
        buffer.sample(9)

        assertEquals(-1, buffer.takeMax(stamps.first()))
        (stamps.drop(1) + eighth).forEach { assertEquals(9, buffer.takeMax(it)) }
    }

    @Test
    fun `concurrent samples never lose a generation or the maximum`() {
        val stamp = buffer.stamp()
        val threadCount = 4
        val samplesPerThread = 10_000
        val start = CountDownLatch(1)
        val threads = List(threadCount) { offset ->
            thread {
                start.await()
                for (i in 1..samplesPerThread) {
                    buffer.sample(i * threadCount + offset)
                }
            }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(10)) }

        assertEquals(samplesPerThread * threadCount + threadCount - 1, buffer.takeMax(stamp))
        assertEquals((samplesPerThread * threadCount).toLong(), buffer.stamp() - stamp)
    }
}
