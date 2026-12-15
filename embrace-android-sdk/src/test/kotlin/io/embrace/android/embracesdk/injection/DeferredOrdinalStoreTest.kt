package io.embrace.android.embracesdk.injection

import io.embrace.android.embracesdk.internal.injection.DeferredOrdinalStore
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class DeferredOrdinalStoreTest {

    @Test
    fun `two first calls resolve the store once`() {
        val resolved = AtomicInteger()
        val counter = AtomicInteger()
        val store = DeferredOrdinalStore(
            lazy {
                resolved.incrementAndGet()
                Thread.sleep(50)
                object : OrdinalStore {
                    override fun incrementAndGet(ordinal: Ordinal, scope: String?, seed: () -> Int): Int =
                        counter.incrementAndGet()
                }
            },
        )
        val start = CountDownLatch(1)
        val results = ConcurrentLinkedQueue<Int>()
        val threads = List(2) {
            thread {
                start.await(5, TimeUnit.SECONDS)
                results.add(store.incrementAndGet(Ordinal.Session))
            }
        }
        start.countDown()
        threads.forEach { it.join(5_000) }

        assertEquals(1, resolved.get())
        assertEquals(setOf(1, 2), results.toSet())
    }
}
