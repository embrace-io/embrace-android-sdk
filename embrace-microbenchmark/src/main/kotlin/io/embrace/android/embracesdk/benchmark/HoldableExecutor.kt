package io.embrace.android.embracesdk.benchmark

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.RunnableScheduledFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * An executor whose work can be held, so that a benchmark can count what the thread that hands work over does and nothing
 * of what the thread that does the work does.
 *
 * While [held], every task, delayed or not, is queued and none runs until [runQueued] runs them one by one, in the order they
 * were handed over, on the thread that calls it. That is what a worker that is never scheduled looks like to the code that
 * hands it work.
 *
 * Once released, every task goes to a scheduled executor with a thread of its own, as it does in the SDK: a task with no delay
 * runs at once, and a task with a delay is put in the executor's queue with its delay, which is the cost of handing it over.
 * The delays in the SDK's writers are there to coalesce writes, and a benchmark must not wait on them, so [settle] takes what
 * is still waiting out of the queue and runs it on the caller's thread, then waits until the thread is idle.
 */
internal class HoldableExecutor(held: Boolean = true) : AbstractExecutorService(), ScheduledExecutorService {

    @Volatile
    var held: Boolean = held

    private val queue = ConcurrentLinkedQueue<Runnable>()
    private val handedOver = AtomicInteger()
    private val thread: ScheduledThreadPoolExecutor by lazy {
        ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "state-benchmark-worker").apply { isDaemon = true }
        }
    }

    /**
     * How many tasks are queued and have not run.
     */
    fun queuedCount(): Int = queue.size

    /**
     * How many tasks have ever been handed to this executor.
     */
    fun handedOverCount(): Int = handedOver.get()

    /**
     * Runs every queued task on this thread, including the ones that tasks queue as they run, and returns how many ran.
     */
    fun runQueued(): Int {
        var ran = 0
        while (true) {
            val task = queue.poll() ?: return ran
            task.run()
            ran++
        }
    }

    /**
     * Where the executor is released: runs on this thread what is still waiting out its delay, and waits until the worker
     * thread has nothing to do. What is handed over while held is handed to the worker thread first.
     */
    fun settle() {
        while (true) {
            val task = queue.poll() ?: break
            thread.execute(task)
        }
        thread.submit {}.get()
        while (true) {
            val waiting = thread.queue.toList()
            if (waiting.isEmpty()) {
                break
            }
            for (task in waiting) {
                if (thread.queue.remove(task)) {
                    (task as RunnableScheduledFuture<*>).run()
                }
            }
        }
        thread.submit {}.get()
        if (queue.isNotEmpty()) {
            settle()
        }
    }

    override fun execute(command: Runnable) {
        handedOver.incrementAndGet()
        if (held) {
            queue.add(command)
        } else {
            thread.execute(command)
        }
    }

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
        handedOver.incrementAndGet()
        if (!held) {
            return thread.schedule(command, delay, unit)
        }
        return QueuedTask(Callable { command.run() }, unit.toMillis(delay)).also { queue.add(it) }
    }

    override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> {
        handedOver.incrementAndGet()
        if (!held) {
            return thread.schedule(callable, delay, unit)
        }
        return QueuedTask(callable, unit.toMillis(delay)).also { queue.add(it) }
    }

    override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
        throw UnsupportedOperationException()

    override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        throw UnsupportedOperationException()

    override fun shutdown() {
        queue.clear()
        thread.shutdown()
    }

    override fun shutdownNow(): MutableList<Runnable> {
        val pending = queue.toMutableList()
        queue.clear()
        thread.shutdownNow()
        return pending
    }

    override fun isShutdown(): Boolean = thread.isShutdown

    override fun isTerminated(): Boolean = thread.isTerminated

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = thread.awaitTermination(timeout, unit)

    private class QueuedTask<V>(callable: Callable<V>, private val delayMs: Long) : FutureTask<V>(callable), ScheduledFuture<V> {
        override fun getDelay(unit: TimeUnit): Long = unit.convert(delayMs, TimeUnit.MILLISECONDS)

        override fun compareTo(other: Delayed): Int = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
    }
}
