package io.embrace.android.embracesdk.internal.vitals.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Red-team case V21 for C11: `stamp`, `sample` and `takeMax` running at once on one [MaxBuffer]. Belongs beside `MaxBufferTest`,
 * whose concurrency test only samples concurrently.
 */
internal class RedTeamMaxBufferTest {

    /**
     * Two holders, well under the seven slots, so nothing is evicted. One thread only stamps and reads, as a screen starting and
     * stopping on the main thread does. The other stamps, samples, then reads its own stamp, as a focal moment with one janky frame
     * does on the Vitals thread. `stamp`: "Only values sampled after the stamp count towards it"; `takeMax`: "Returns the maximum
     * value sampled after the stamp". So the second thread always reads back at least what it sampled after its own stamp.
     */
    @Test
    fun `a holder reads back its own later sample while another thread stamps and reads`() {
        val buffer = MaxBuffer()
        val stop = AtomicBoolean(false)
        val rounds = AtomicLong()
        val missed = AtomicLong()
        val invalid = AtomicLong()

        val stamper = thread(name = "main-like") {
            while (!stop.get()) {
                buffer.takeMax(buffer.stamp())
            }
        }
        val sampler = thread(name = "vitals-like") {
            var value = 0
            while (!stop.get()) {
                value = value % 1_000 + 1
                val stamp = buffer.stamp()
                buffer.sample(value)
                val max = buffer.takeMax(stamp)
                rounds.incrementAndGet()
                when {
                    max == -1 -> invalid.incrementAndGet()
                    max < value -> missed.incrementAndGet()
                }
            }
        }
        Thread.sleep(RUN_MS)
        stop.set(true)
        stamper.join()
        sampler.join()

        assertEquals("stamps read as invalid, of ${rounds.get()} rounds", 0L, invalid.get())
        assertEquals("reads that missed the holder's own sample, of ${rounds.get()} rounds", 0L, missed.get())
    }

    private companion object {
        const val RUN_MS = 3_000L
    }
}
