package io.embrace.android.embracesdk.benchmark.state

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Runs each task on the thread that submits it, so a benchmark can measure the work a worker does as part of one call. Nothing
 * here is ever scheduled for later.
 */
internal class InlineScheduledExecutorService : AbstractExecutorService(), ScheduledExecutorService {

    @Volatile
    private var shutdown = false

    override fun execute(command: Runnable) = command.run()

    override fun shutdown() {
        shutdown = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        shutdown = true
        return mutableListOf()
    }

    override fun isShutdown(): Boolean = shutdown

    override fun isTerminated(): Boolean = shutdown

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = notScheduled()

    override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> = notScheduled()

    override fun scheduleAtFixedRate(
        command: Runnable,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = notScheduled()

    override fun scheduleWithFixedDelay(
        command: Runnable,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = notScheduled()

    private fun notScheduled(): Nothing = error("Nothing is scheduled by the state benchmarks")
}
