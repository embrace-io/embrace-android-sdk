package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class StateWindowTest {

    private val window = StateWindow()

    private fun snapshot(seq: Long): StateSnapshot = StateSnapshot.EMPTY.with(seq, "s", StateValue(seq.toString()))

    @Test
    fun `a new window holds the empty snapshot for every time`() {
        assertSame(StateSnapshot.EMPTY, window.current())
        assertSame(StateSnapshot.EMPTY, window.at(0))
        assertSame(StateSnapshot.EMPTY, window.at(Long.MAX_VALUE))
        assertSame(StateSnapshot.EMPTY, window.at(Long.MIN_VALUE + 1))
    }

    @Test
    fun `a time equal to the moment of a change counts as after it`() {
        val s1 = snapshot(1)
        window.add(s1, recordedAtMs = 100)

        assertSame(StateSnapshot.EMPTY, window.at(99))
        assertSame(s1, window.at(100))
        assertSame(s1, window.at(1_000))
        assertSame(s1, window.current())
    }

    @Test
    fun `several changes in one millisecond resolve to the last of them`() {
        window.add(snapshot(1), recordedAtMs = 100)
        window.add(snapshot(2), recordedAtMs = 100)
        val s3 = snapshot(3)
        window.add(s3, recordedAtMs = 100)

        assertSame(s3, window.at(100))
    }

    @Test
    fun `a time between changes resolves to the last change at or before it`() {
        val s2 = snapshot(2)
        window.add(snapshot(1), recordedAtMs = 100)
        window.add(s2, recordedAtMs = 100)
        window.add(snapshot(3), recordedAtMs = 200)

        assertSame(s2, window.at(100))
        assertSame(s2, window.at(199))
        assertEquals(3L, window.at(200)?.seq)
    }

    @Test
    fun `a lookup time equal to or later than the latest change returns the latest snapshot`() {
        window.add(snapshot(1), recordedAtMs = 100)
        val s2 = snapshot(2)
        window.add(s2, recordedAtMs = 200)

        assertSame(s2, window.at(200))
        assertSame(s2, window.at(Long.MAX_VALUE))
    }

    @Test
    fun `the empty snapshot is still kept after 63 changes`() {
        for (i in 1L..63L) {
            window.add(snapshot(i), recordedAtMs = 100 + i)
        }
        assertSame(StateSnapshot.EMPTY, window.at(50))
        assertEquals(1L, window.at(101)?.seq)
    }

    @Test
    fun `after 64 changes a lookup time before the earliest retained snapshot returns null`() {
        for (i in 1L..64L) {
            window.add(snapshot(i), recordedAtMs = 100 + i)
        }
        assertNull(window.at(50))
        assertNull(window.at(100))
        assertEquals(1L, window.at(101)?.seq)
        assertEquals(64L, window.current().seq)
    }

    @Test
    fun `old snapshots fall out as more changes are added`() {
        for (i in 1L..100L) {
            window.add(snapshot(i), recordedAtMs = 100 + i)
        }
        assertNull(window.at(136))
        assertEquals(37L, window.at(137)?.seq)
    }

    @Test
    fun `reads from other threads get the snapshot that held at the time asked for, or none`() {
        val total = 200_000L
        val readerCount = 4
        val failure = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(readerCount + 1)
        val writerFinished = AtomicBoolean(false)

        val writer = Thread {
            try {
                for (i in 1L..total) {
                    window.add(snapshot(i), recordedAtMs = i)
                }
            } catch (exc: Throwable) {
                failure.compareAndSet(null, exc)
            } finally {
                writerFinished.set(true)
                done.countDown()
            }
        }
        val readers = List(readerCount) { id ->
            Thread {
                try {
                    val random = Random(id.toLong())
                    var lastSeen = 0L
                    while (!writerFinished.get()) {
                        val time = random.nextInt(total.toInt()).toLong() + 1
                        val before = window.current().seq
                        val found = window.at(time)
                        val current = window.current().seq

                        // each snapshot is recorded at the time that equals its number, so a time the writer has passed
                        // has one answer. It is missing only once newer snapshots have pushed it out, and its slot is
                        // written over just before the snapshot that takes it becomes the current one
                        if (found != null) {
                            check(found.seq <= time) { "time $time got the later snapshot ${found.seq}" }
                            check(found.seq >= minOf(time, before)) { "time $time got the earlier snapshot ${found.seq}" }
                        } else {
                            check(current - time >= STATE_WINDOW_SIZE - 1) { "time $time got nothing with $current the newest" }
                        }
                        check(current >= lastSeen) { "current went from $lastSeen to $current" }
                        lastSeen = current
                    }
                } catch (exc: Throwable) {
                    failure.compareAndSet(null, exc)
                } finally {
                    done.countDown()
                }
            }
        }
        readers.forEach { it.start() }
        writer.start()

        assertTrue(done.await(60, TimeUnit.SECONDS))
        assertNull(failure.get())
        assertEquals(total, window.current().seq)
    }
}
