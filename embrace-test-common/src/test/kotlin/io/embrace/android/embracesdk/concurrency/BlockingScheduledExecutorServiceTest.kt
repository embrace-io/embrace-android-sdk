package io.embrace.android.embracesdk.concurrency

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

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

    @Test
    fun `due tasks are queued and the rest cancelled as a real worker pool's close does, and the executor stays open`() {
        val clock = FakeClock()
        val executor = BlockingScheduledExecutorService(fakeClock = clock, blockingMode = true)
        var dueRuns = 0
        var laterRuns = 0
        var periodicRuns = 0
        executor.schedule({ dueRuns++ }, 1, TimeUnit.SECONDS)
        val later = executor.schedule({ laterRuns++ }, 1, TimeUnit.HOURS)
        val queuedPeriodic = executor.scheduleAtFixedRate({ periodicRuns++ }, 0, 1, TimeUnit.SECONDS)
        val duePeriodic = executor.scheduleWithFixedDelay({ periodicRuns++ }, 1, 1, TimeUnit.SECONDS)
        clock.tick(TimeUnit.SECONDS.toMillis(1))

        executor.queueDueTasks()
        executor.cancelPendingTasks()

        assertEquals(0, executor.scheduledTasksCount())
        assertTrue(later.isCancelled)
        assertTrue(queuedPeriodic.isCancelled)
        assertTrue(duePeriodic.isCancelled)
        // in blocking mode the due task waits in the queue for the test, as any queued task does
        assertEquals(0, dueRuns)
        executor.runCurrentlyBlocked()
        assertEquals(1, dueRuns)

        executor.moveForwardAndRunBlocked(TimeUnit.HOURS.toMillis(2))
        assertEquals(0, laterRuns)
        assertEquals(0, periodicRuns)

        var afterRuns = 0
        executor.submit { afterRuns++ }
        executor.runCurrentlyBlocked()
        assertEquals(1, afterRuns)
    }

    @Test
    fun `due periodic tasks and delayed work scheduled by a due task while it is queued are cancelled, not run`() {
        val clock = FakeClock()
        val executor = BlockingScheduledExecutorService(fakeClock = clock, blockingMode = false)
        var dueRuns = 0
        var scheduledRuns = 0
        var periodicRuns = 0
        val duePeriodic = executor.scheduleAtFixedRate({ periodicRuns++ }, 1, 1, TimeUnit.SECONDS)
        lateinit var retry: Runnable
        retry = Runnable {
            dueRuns++
            executor.schedule({ scheduledRuns++ }, 1, TimeUnit.HOURS)
            executor.schedule(retry, 1, TimeUnit.SECONDS)
        }
        executor.schedule(retry, 1, TimeUnit.SECONDS)
        clock.tick(TimeUnit.SECONDS.toMillis(1))

        executor.queueDueTasks()
        assertEquals(1, dueRuns)
        assertEquals(0, periodicRuns)
        assertTrue(duePeriodic.isCancelled)
        executor.cancelPendingTasks()

        assertEquals(0, executor.scheduledTasksCount())
        executor.moveForwardAndRunBlocked(TimeUnit.HOURS.toMillis(2))
        assertEquals(1, dueRuns)
        assertEquals(0, scheduledRuns)
        assertEquals(0, periodicRuns)
        assertFalse(executor.isShutdown)
    }
}
