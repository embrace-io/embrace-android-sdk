package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.session.orchestrator.TelemetryWriteScheduler.WriteStrategy
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * arm() publishes its scheduled task to `trigger` only after worker.schedule returns. A disarm that lands in between
 * finds nothing to cancel, so the delayed task survives and a crash drain waits for it.
 */
internal class RedTeamA9ArmDisarmRaceTest {

    private companion object {
        const val DELAY_MS = 1000L
    }

    private val scheduleReturned = CountDownLatch(1)
    private val insideSchedule = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val executor = object : ScheduledThreadPoolExecutor(1) {
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            val real = super.schedule(command, delay, unit)
            // submit() reaches this method with no delay: only the debounced write is held
            if (unit.toMillis(delay) != DELAY_MS) {
                return real
            }
            // the task now exists in the queue but arm() has not stored it yet
            insideSchedule.countDown()
            release.await(10, TimeUnit.SECONDS)
            return real
        }
    }.apply { removeOnCancelPolicy = true }

    private val written = mutableListOf<List<String>>()

    private fun createScheduler() = TelemetryWriteScheduler(
        worker = BackgroundWorker(executor),
        delayMs = DELAY_MS,
        queue = CompactingTelemetryQueue<String> { it },
        guard = { it },
        onWrite = { written.add(it) },
    )

    @Test
    fun `takePending during arm leaves no delayed task for the crash drain to wait on`() {
        val scheduler = createScheduler()
        val armer = Thread { scheduler.write(WriteStrategy.Debounced, "a"); scheduleReturned.countDown() }
        armer.start()
        assertTrue("arm never reached worker.schedule", insideSchedule.await(5, TimeUnit.SECONDS))
        // the interleaving: the armer is parked inside schedule, after creating the task and before trigger.set
        assertEquals("the delayed task should exist while the armer is parked", 1, executor.queue.size)

        val pending = scheduler.takePending()
        assertEquals(listOf("a"), pending)

        release.countDown()
        armer.join(5000)
        assertTrue(scheduleReturned.await(5, TimeUnit.SECONDS))

        assertEquals("a delayed write task is still queued after takePending", 0, executor.queue.size)
        val start = System.nanoTime()
        executor.shutdown()
        executor.awaitTermination(3000, TimeUnit.MILLISECONDS)
        val drainMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("crash drain waited $drainMs ms of a $DELAY_MS ms delay", drainMs < DELAY_MS / 4)
    }

    @Test
    fun `flush during arm leaves no delayed task for the crash drain to wait on`() {
        val scheduler = createScheduler()
        val armer = Thread { scheduler.write(WriteStrategy.Debounced, "a") }
        armer.start()
        assertTrue("arm never reached worker.schedule", insideSchedule.await(5, TimeUnit.SECONDS))
        assertEquals(1, executor.queue.size)

        // flush submits the immediate write; wait for it on the worker once released
        scheduler.flush()
        release.countDown()
        armer.join(5000)

        val start = System.nanoTime()
        executor.shutdown()
        executor.awaitTermination(3000, TimeUnit.MILLISECONDS)
        val drainMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("crash drain waited $drainMs ms of a $DELAY_MS ms delay", drainMs < DELAY_MS / 4)
    }
}
