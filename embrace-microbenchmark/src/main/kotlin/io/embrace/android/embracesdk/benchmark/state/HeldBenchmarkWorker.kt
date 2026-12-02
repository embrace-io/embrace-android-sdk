package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * A worker of one thread, as the SDK's are, that can be held busy so that tasks queue behind it and run nowhere, and released so
 * that what queued runs before the next hold. Holding it is how a benchmark measures the reporting thread's work alone, and
 * releasing it now and then keeps what queued from growing without bound.
 */
internal class HeldBenchmarkWorker : AutoCloseable {

    private val executor = ScheduledThreadPoolExecutor(1)
    private val gate = Semaphore(0)

    val worker: BackgroundWorker = BackgroundWorker(executor)

    @Volatile
    private var held = false

    /**
     * Keeps the worker's thread busy until [release].
     */
    fun hold() {
        if (held) {
            return
        }
        held = true
        executor.submit { gate.acquireUninterruptibly() }
    }

    /**
     * Lets the worker run everything that queued while it was held, and waits until it has.
     */
    fun release() {
        if (!held) {
            return
        }
        held = false
        gate.release()
        awaitIdle()
    }

    /**
     * Waits until every task submitted so far has run. The worker must not be held.
     */
    fun awaitIdle() {
        executor.submit {}.get(IDLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() {
        gate.release()
        executor.shutdownNow()
    }

    private companion object {
        const val IDLE_TIMEOUT_SECONDS = 60L
    }
}
