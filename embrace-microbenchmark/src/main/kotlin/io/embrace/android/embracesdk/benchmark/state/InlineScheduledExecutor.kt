package io.embrace.android.embracesdk.benchmark.state

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Runs what it is handed at once, on the thread that hands it over, and never anything later or again.
 */
internal class InlineScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {

    @Volatile
    private var shutdown = false

    override fun execute(command: Runnable) {
        if (!shutdown) {
            command.run()
        }
    }

    override fun shutdown() {
        shutdown = true
    }

    override fun shutdownNow(): List<Runnable> {
        shutdown = true
        return emptyList()
    }

    override fun isShutdown(): Boolean = shutdown

    override fun isTerminated(): Boolean = shutdown

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = unsupported()

    override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> = unsupported()

    override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
        unsupported()

    override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        unsupported()

    private fun unsupported(): Nothing = throw UnsupportedOperationException("the journal's worker is never asked to run work later")
}
