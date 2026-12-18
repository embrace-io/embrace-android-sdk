package io.embrace.android.embracesdk.concurrency

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class BlockingScheduledExecutorServiceTest {

    /**
     * A real scheduled executor runs delayed one-shot tasks after shutdown but drops periodic ones. A periodic task that ran
     * on shutdown here would reschedule itself and be drained again, forever.
     */
    @Test
    fun `shutdown runs delayed one-shot tasks and drops periodic ones`() {
        val executor = BlockingScheduledExecutorService(fakeClock = FakeClock(), blockingMode = false)
        var delayedRuns = 0
        var periodicRuns = 0
        executor.schedule({ delayedRuns++ }, 1, TimeUnit.SECONDS)
        val periodic = executor.scheduleWithFixedDelay({ periodicRuns++ }, 1, 1, TimeUnit.SECONDS)

        executor.shutdown()

        assertEquals(1, delayedRuns)
        assertEquals(0, periodicRuns)
        assertTrue(periodic.isCancelled)
        assertEquals(0, executor.scheduledTasksCount())
    }

    @Test
    fun `a periodic task running when the executor shuts down is not rescheduled`() {
        val executor = BlockingScheduledExecutorService(fakeClock = FakeClock(), blockingMode = false)
        var runs = 0
        executor.scheduleAtFixedRate(
            {
                runs++
                executor.shutdown()
            },
            0,
            1,
            TimeUnit.SECONDS,
        )

        assertEquals(1, runs)
        assertEquals(0, executor.scheduledTasksCount())
    }

    /**
     * A faked worker stands in for a single-threaded executor, whose code under test relies on the tasks one thread submits
     * running in that order. A real thread can submit while another thread runs tasks queued earlier.
     */
    @Test
    fun `tasks submitted while another thread drains the queue are left to that thread and run after those queued before them`() {
        val executor = BlockingScheduledExecutorService(fakeClock = FakeClock(), blockingMode = true)
        val ran = CopyOnWriteArrayList<Pair<String, Thread>>()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        executor.submit {
            firstStarted.countDown()
            releaseFirst.await(5, TimeUnit.SECONDS)
            ran.add("first" to Thread.currentThread())
        }
        executor.submit { ran.add("second" to Thread.currentThread()) }

        val drainer = thread { executor.blockingMode = false }
        try {
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            val submitter = thread {
                executor.submit { ran.add("third" to Thread.currentThread()) }
                executor.submit { ran.add("fourth" to Thread.currentThread()) }
            }
            submitter.join(5_000)
            assertFalse(submitter.isAlive)
            assertEquals(emptyList<Pair<String, Thread>>(), ran)
        } finally {
            releaseFirst.countDown()
        }
        drainer.join(5_000)

        assertFalse(drainer.isAlive)
        assertEquals(listOf("first", "second", "third", "fourth").map { it to drainer }, ran)
    }
}
