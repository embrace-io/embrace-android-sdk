package io.embrace.android.embracesdk.internal.vitals.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.concurrent.thread

/**
 * Red-team reproductions of F31: a stamp that races a sample can share a generation with an earlier stamp.
 */
internal class RedTeamMaxBufferTest {

    /**
     * Holder A stamps, then a sample of 777 begins while holder B stamps. A stamped before the sample began, so it must read 777.
     * When B's stamp reads the generation before the sample updates it but claims its slot after the sample passed, A and B share a
     * generation, B's slot holds 0 and `takeMax` matches by generation alone. B reads first, then A reads: A must still get 777.
     * Races until the first round where A lost the sample, up to [ROUNDS] rounds or [TIME_LIMIT_MS].
     */
    @Test
    fun `F31 a holder that stamped before a sample reads it even when a later stamp races that sample`() {
        val buffer = MaxBuffer()
        val go = AtomicInteger()
        val done = AtomicInteger()
        val stop = AtomicInteger()
        val sampler = thread(name = "sampler") {
            var seen = 0
            while (stop.get() == 0) {
                val round = go.get()
                if (round > seen) {
                    seen = round
                    buffer.sample(777)
                    done.set(round)
                }
            }
        }
        val deadline = System.nanoTime() + TIME_LIMIT_MS * 1_000_000L
        var lost = ""
        var round = 0
        while (round < ROUNDS && lost.isEmpty() && System.nanoTime() < deadline) {
            round++
            val stampA = buffer.stamp()
            go.set(round)
            val stampB = buffer.stamp()
            while (done.get() != round) {
                Thread.onSpinWait()
            }
            val b = buffer.takeMax(stampB)
            val a = buffer.takeMax(stampA)
            if (a != 777) {
                lost = "round $round: stampA=$stampA stampB=$stampB -> B's takeMax=$b, A's takeMax=$a"
            }
        }
        stop.set(1)
        sampler.join()
        assertTrue("A stamped before the sample and read no maximum: $lost (rounds run: $round)", lost.isEmpty())
    }

    /**
     * The state that race leaves, written straight into the slots: slot 1 is A's (generation 1, raised to 777), slot 2 is B's
     * (generation 1, still 0). Reached through reflection because one thread cannot interleave inside `stamp`.
     */
    @Test
    fun `F31 two slots of one generation with different values are read by their own holders`() {
        val buffer = MaxBuffer()
        val boxed: Any = buffer
        val slots = MaxBuffer::class.java.getDeclaredField("buffer").apply { isAccessible = true }.get(boxed) as AtomicLongArray
        slots.set(0, 2L shl 32)
        slots.set(1, (1L shl 32) or 777L)
        slots.set(2, 1L shl 32)

        buffer.takeMax(1L) // holder B, whose own slot holds 0
        assertEquals("holder A, whose slot holds 777", 777, buffer.takeMax(1L))
    }

    private companion object {
        const val ROUNDS = 5_000_000
        const val TIME_LIMIT_MS = 20_000L
    }
}
