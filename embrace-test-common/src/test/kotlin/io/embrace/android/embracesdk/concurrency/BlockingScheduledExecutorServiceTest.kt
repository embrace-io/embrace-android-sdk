package io.embrace.android.embracesdk.concurrency

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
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
     * running in that order. A real thread can submit while another thread drains tasks queued earlier.
     */
    @Test
    fun `a task submitted in non-blocking mode runs on its submitter's thread and leaves queued tasks to the thread draining`() {
        val executor = BlockingScheduledExecutorService(fakeClock = FakeClock(), blockingMode = true)
        val ranOn = ConcurrentHashMap<String, Thread>()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        executor.submit {
            firstStarted.countDown()
            releaseFirst.await(5, TimeUnit.SECONDS)
            ranOn["first"] = Thread.currentThread()
        }
        executor.submit { ranOn["second"] = Thread.currentThread() }

        val drainer = thread { executor.blockingMode = false }
        val submitter: Thread
        try {
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            submitter = thread { executor.submit { ranOn["third"] = Thread.currentThread() } }
            submitter.join(5_000)
            assertFalse(submitter.isAlive)
            assertEquals(mapOf("third" to submitter), ranOn)
        } finally {
            releaseFirst.countDown()
        }
        drainer.join(5_000)

        assertFalse(drainer.isAlive)
        assertEquals(mapOf("first" to drainer, "second" to drainer, "third" to submitter), ranOn)
    }
}
