package io.embrace.android.embracesdk.concurrency

import io.embrace.android.embracesdk.assertions.assertCountedDown
import io.embrace.android.embracesdk.fakes.FakeClock
import java.util.LinkedList
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RunnableScheduledFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * An [ScheduledExecutorService] to be used for tests that will block the execution of tasks until explicitly unblocked. You can simulate
 * moving forward in time to triggered the execution of tasks scheduled for the future, and they will be run in the appropriate execution
 * order on the current thread.
 *
 * Note that worked to be run immediately will be sent directly to the instance of [ScheduledExecutorService] used internally. Work
 * scheduled for the future will be stored in separately until it is time for it to execute, which will be done on the delegate.
 *
 * Limitations:
 *
 * - [awaitTermination] is not implemented and will throw a [NotImplementedError]. Code that requires that method cannot use this.
 * - The value of [ScheduledFuture.get] for [schedule] when you pass in a [Callable] will not return the execution result.
 *
 */
class BlockingScheduledExecutorService(
    private val fakeClock: FakeClock = FakeClock(),
    blockingMode: Boolean = true,
) : AbstractExecutorService(), ScheduledExecutorService {
    private val scheduledTasks = PriorityBlockingQueue(10, BlockedScheduledFutureTaskComparator())
    private val periodicTasks: MutableSet<BlockedFutureScheduledTask<*>> = ConcurrentHashMap.newKeySet()
    private val delegateExecutorService = BlockableExecutorService(blockingMode = blockingMode)
    private val pollLock = Any()

    var blockingMode: Boolean
        get() = delegateExecutorService.blockingMode
        set(value) {
            delegateExecutorService.blockingMode = value
        }

    /**
     * Run all tasks due to run at the current time and return when all the tasks have finished running. This does not include tasks
     * submitted during the running of these tasks.
     */
    fun runCurrentlyBlocked() {
        rejectIfShutdown()
        pollDueTasks().forEach { submit(it) }
        delegateExecutorService.runCurrentlyBlocked()
    }

    /**
     * Move time forward and run the tasks that are expected to be run by that time.
     */
    fun moveForwardAndRunBlocked(timeIncrementMs: Long) {
        rejectIfShutdown()
        fakeClock.tick(timeIncrementMs)
        runCurrentlyBlocked()
    }

    /**
     * Moves the delayed one-shot tasks already due into the queue, to run as queued tasks do, as a real worker pool's close lets
     * them run, and cancels the periodic tasks already due, which it drops. What the one-shot tasks schedule is left for
     * [cancelPendingTasks].
     */
    fun queueDueTasks() {
        rejectIfShutdown()
        val (periodic, oneShot) = pollDueTasks().partition { it.isPeriodic }
        periodic.forEach { it.cancel(false) }
        oneShot.forEach { task ->
            // a due task run inline can shut this executor down, which then drops the rest, as a shut-down worker does
            try {
                submit(task)
            } catch (exc: RejectedExecutionException) {
                task.cancel(false)
            }
        }
    }

    /**
     * Cancels what a real worker pool's close drops: every periodic task, queued or waiting, and every delayed task still
     * waiting. Unlike [shutdown], the executor still accepts and runs work.
     */
    fun cancelPendingTasks() {
        // each task leaves the set as it is cancelled, so one scheduled meanwhile stays tracked for the next call. Arrays, as
        // toList() reads the size first and throws when another thread empties the collection before it takes the element
        periodicTasks.toTypedArray().forEach { it.cancel(false) }
        scheduledTasks.toTypedArray().forEach { it.cancel(false) }
    }

    fun scheduledTasksCount(): Int = scheduledTasks.size

    fun tasksBlockedCount(): Int = delegateExecutorService.tasksBlockedCount()

    var submitCount: Int = 0

    override fun execute(command: Runnable?) {
        submitCount++
        requireNotNull(command)
        delegateExecutorService.execute(command)
    }

    override fun submit(task: Runnable?): Future<*> {
        submitCount++
        requireNotNull(task)
        return delegateExecutorService.submit(task)
    }

    override fun shutdown() {
        drainToDelegate()
        delegateExecutorService.shutdown()
    }

    override fun shutdownNow(): MutableList<Runnable> {
        drainToDelegate()
        return delegateExecutorService.shutdownNow()
    }

    override fun isShutdown(): Boolean = delegateExecutorService.isShutdown

    override fun isTerminated(): Boolean = delegateExecutorService.isTerminated

    override fun awaitTermination(timeout: Long, unit: TimeUnit?): Boolean = throw UnsupportedOperationException()

    override fun schedule(command: Runnable?, delay: Long, unit: TimeUnit?): ScheduledFuture<Unit> {
        requireNotNull(command)
        requireNotNull(unit)
        require(delay >= 0) { "The delay parameter cannot be negative" }

        rejectIfShutdown()
        val futureTask = BlockedFutureScheduledTask<Unit>(
            runnable = command,
            executionTimeMs = fakeClock.now() + unit.toMillis(delay),
        )

        submitOrQueue(delay, futureTask)

        return futureTask
    }

    /**
     * This implementation is only partially working as the [ScheduledFuture] doesn't return the result of the [Callable]. This needs to be
     * fixed if need to test the result of the [Callable] run from the [ScheduledFuture]... in the future.
     */
    override fun <V> schedule(callable: Callable<V>?, delay: Long, unit: TimeUnit?): ScheduledFuture<V> {
        requireNotNull(callable)
        requireNotNull(unit)
        require(delay >= 0) { "The delay parameter cannot be negative" }
        rejectIfShutdown()
        val futureTask = BlockedFutureScheduledTask(
            callable = callable,
            executionTimeMs = fakeClock.now() + unit.toMillis(delay),
        )

        submitOrQueue(delay, futureTask)

        return futureTask
    }

    override fun scheduleAtFixedRate(
        command: Runnable?,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit?,
    ): ScheduledFuture<Unit> {
        requireNotNull(command)
        requireNotNull(unit)
        require(initialDelay >= 0) { "The initialDelay parameter cannot be negative" }
        require(period > 0) { "The period parameter has to be positive number" }
        rejectIfShutdown()
        val futureTask = BlockedFutureScheduledTask<Unit>(
            runnable = command,
            executionTimeMs = fakeClock.now() + unit.toMillis(initialDelay),
            periodMs = unit.toMillis(period),
        )
        periodicTasks.add(futureTask)
        submitOrQueue(initialDelay, futureTask)

        return futureTask
    }

    override fun scheduleWithFixedDelay(
        command: Runnable?,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit?,
    ): ScheduledFuture<Unit> {
        requireNotNull(command)
        requireNotNull(unit)
        require(initialDelay >= 0) { "The initialDelay parameter cannot be negative" }
        require(delay > 0) { "The delay parameter has to be positive number" }
        rejectIfShutdown()
        val futureTask = BlockedFutureScheduledTask<Unit>(
            runnable = command,
            executionTimeMs = fakeClock.now() + unit.toMillis(initialDelay),
            periodMs = unit.toMillis(delay),
            runFromLastExecution = true,
        )
        periodicTasks.add(futureTask)
        submitOrQueue(initialDelay, futureTask)

        return futureTask
    }

    /**
     * Queue a task to run that returns a [CountDownLatch]
     */
    fun queueCompletionTask(): CountDownLatch {
        val latch = CountDownLatch(1)
        submit {
            latch.countDown()
        }
        if (blockingMode) {
            runCurrentlyBlocked()
        }
        return latch
    }

    /**
     * Wait [waitTimeMs] for all the queued up jobs on this executor to finish running
     */
    fun awaitExecutionCompletion(waitTimeMs: Long = 1000L) {
        queueCompletionTask().assertCountedDown(waitTimeMs)
    }

    /**
     * Takes the delayed tasks due by now out of [scheduledTasks], in the order they are due.
     */
    private fun pollDueTasks(): List<BlockedFutureScheduledTask<*>> = synchronized(pollLock) {
        // locked, as a periodic task another poller takes, runs and adds back with a later time would otherwise be taken again
        val dueTasks = LinkedList<BlockedFutureScheduledTask<*>>()
        var nextTask = scheduledTasks.peek()
        while (nextTask != null) {
            nextTask = if (nextTask.executionTimeMs <= fakeClock.now()) {
                // removes the task just checked, not whatever heads the queue now, which another thread may have changed
                if (scheduledTasks.remove(nextTask)) {
                    dueTasks.add(nextTask)
                }
                scheduledTasks.peek()
            } else {
                null
            }
        }
        dueTasks
    }

    private fun <V> submitOrQueue(delay: Long, futureTask: BlockedFutureScheduledTask<V>) {
        if (delay <= 0L) {
            submit(futureTask)
        } else {
            addDelayed(futureTask)
        }
    }

    private fun addDelayed(task: BlockedFutureScheduledTask<*>) {
        scheduledTasks.add(task)
        // a task cancelled before it was added found nothing to remove, so it is removed here instead
        if (task.isCancelled) {
            scheduledTasks.remove(task)
        }
    }

    /**
     * Periodic tasks are cancelled rather than run, matching [java.util.concurrent.ScheduledThreadPoolExecutor]'s default
     * shutdown policy. Running them would re-queue them and drain forever.
     */
    private fun drainToDelegate() {
        do {
            val task = scheduledTasks.poll()
            if (task != null) {
                if (task.isPeriodic) {
                    task.cancel(false)
                } else {
                    submit(task)
                }
            }
        } while (task != null)
    }

    private fun rejectIfShutdown() {
        if (isShutdown) {
            throw RejectedExecutionException()
        }
    }

    private inner class BlockedFutureScheduledTask<V> : FutureTask<V>, RunnableScheduledFuture<V> {
        var executionTimeMs: Long
        private val periodMs: Long
        private val runFromLastExecution: Boolean

        constructor(
            runnable: Runnable,
            executionTimeMs: Long,
            periodMs: Long = 0L,
            runFromLastExecution: Boolean = false,
        ) : super(runnable, null) {
            this.executionTimeMs = executionTimeMs
            this.periodMs = periodMs
            this.runFromLastExecution = runFromLastExecution
        }

        constructor(
            callable: Callable<V>,
            executionTimeMs: Long,
        ) : super(callable) {
            this.executionTimeMs = executionTimeMs
            this.periodMs = 0L
            this.runFromLastExecution = false
        }

        override fun run() {
            if (!isPeriodic) {
                super.run()
            } else {
                // as with a real executor, a run that throws (or a cancelled task) is not rescheduled
                if (!runAndReset() || isShutdown) {
                    periodicTasks.remove(this)
                    return
                }
                if (runFromLastExecution) {
                    executionTimeMs = fakeClock.now() + periodMs
                } else {
                    executionTimeMs += periodMs
                }
                if (executionTimeMs <= fakeClock.now()) {
                    submit(this)
                    runCurrentlyBlocked()
                } else {
                    addDelayed(this)
                }
            }
        }

        override fun compareTo(other: Delayed?): Int {
            requireNotNull(other)
            val delay = executionTimeMs - fakeClock.now()
            return delay.compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        }

        override fun getDelay(unit: TimeUnit?): Long {
            requireNotNull(unit)
            return unit.convert(executionTimeMs - fakeClock.now(), TimeUnit.MILLISECONDS)
        }

        override fun isPeriodic(): Boolean = periodMs != 0L

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            val cancelled = super.cancel(mayInterruptIfRunning)
            if (cancelled) {
                scheduledTasks.remove(this)
                periodicTasks.remove(this)
            }
            return cancelled
        }
    }

    private class BlockedScheduledFutureTaskComparator : Comparator<BlockedFutureScheduledTask<*>> {
        override fun compare(taskA: BlockedFutureScheduledTask<*>, taskB: BlockedFutureScheduledTask<*>): Int {
            return taskA.executionTimeMs.compareTo(taskB.executionTimeMs)
        }
    }
}
