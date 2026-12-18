package io.embrace.android.embracesdk.concurrency

import org.jetbrains.annotations.TestOnly
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * An [ExecutorService] that can be set to a mode that blocks tasks from executing unless explicitly unblocked. In either mode,
 * when they run, they are executed on a calling thread rather than a thread of its own, so their execution is predictable in tests.
 *
 * While blocking mode defaults to false, it can be instantiated in in blocking mode using the constructor parameter "blockingMode"
 * (and subsequently toggled using the [blockingMode] attribute). So by default, this executor behaves like
 * [com.google.common.util.concurrent.MoreExecutors.newDirectExecutorService] unless switched to blocking mode.
 *
 * Tasks submitted from different threads run one at a time, in the order they were queued, as on the single-threaded executor
 * this stands in for. When another thread is already running this executor's tasks, a submitted task is left to that thread and
 * may not have run when the submit returns. Changing [blockingMode], [runCurrentlyBlocked] and [runNext] wait for that thread to
 * finish. A task submitted by a running task, in non-blocking mode, runs before the running task finishes, along with any task
 * another thread queued ahead of it. Submissions that keep the queue from emptying keep the thread draining it busy, and hold off
 * [runCurrentlyBlocked], [runNext] and clearing [blockingMode] up to their bound; setting [blockingMode] stops the drain.
 */
class BlockableExecutorService(
    blockingMode: Boolean = false,
    private val testWaitMs: Long = TEST_WAIT_MS,
    private val shutdownWaitMs: Long = SHUTDOWN_WAIT_MS,
) : AbstractExecutorService() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    @Volatile
    private var shutdown = false

    // Guards accepting a task, taking one to run, changing blocking mode and shutting down, so each sees the queue and the
    // flags in one step: shutdown's last drain finds every task accepted before it, and a drainer takes no task after blocking
    // resumes or shutdownNow empties the queue.
    private val acceptLock = Any()

    // tasks ever queued and taken from the queue, guarded by acceptLock, so a switch to blocking mode can run exactly the tasks
    // accepted before it whoever else takes some
    private var queuedCount = 0L
    private var takenCount = 0L

    // the queued count when blocking last resumed, guarded by acceptLock: what was queued before it runs before any switch returns
    private var blockCutoff = 0L

    // One thread drains at a time. A submitter that finds another thread draining leaves its task to that thread: waiting
    // could deadlock if the submitter holds a lock the running task needs. Only test-thread operations and shutdown wait for a
    // drain, each for a bounded time (see withDrainLock and lockForShutdown).
    private val drainLock = ReentrantLock()

    /**
     * Whether submitted tasks wait to be run explicitly. Setting it waits for any thread running tasks, so the tasks submitted
     * before blocking resumes have run and none runs after, and when it is cleared the waiting tasks run in order.
     */
    @Volatile
    var blockingMode: Boolean = blockingMode
        set(value) {
            if (value) {
                // A test kills a process by blocking and dropping what is queued, so what was accepted before blocking resumes
                // runs first. Its cutoff is taken with the flip, which also stops another thread draining after its current task, so a
                // steady stream of submissions can't hold the switch off.
                synchronized(acceptLock) {
                    if (unblocked) {
                        blockCutoff = queuedCount
                    }
                    field = true
                }
                withDrainLock { runTasks { takenCount < blockCutoff } }
            } else {
                withDrainLock {
                    synchronized(acceptLock) {
                        field = false
                    }
                    runTasks { unblocked }
                }
            }
        }

    // once shut down, what is left runs whatever the mode
    private val unblocked: Boolean
        get() = !blockingMode || shutdown

    /**
     * Unblock and run all submitted tasks. New submissions will NOT be run until explicitly told to after the current batch of tasks
     * are completed.
     */
    fun runCurrentlyBlocked() {
        rejectIfShutdown()
        withDrainLock {
            // by position in the queue rather than a count, as a running task can take tasks itself and submit more
            val cutoff = synchronized(acceptLock) { queuedCount }
            runTasks { takenCount < cutoff }
        }
    }

    /**
     * Unblock and run one (1) submitted task at the head of the queue if it exists
     */
    fun runNext() {
        rejectIfShutdown()
        withDrainLock { runTasks(limit = 1) }
    }

    /**
     * Return the number of blocked tasks
     */
    fun tasksBlockedCount(): Int = tasks.size

    @TestOnly
    override fun execute(command: Runnable?) {
        checkNotNull(command)
        synchronized(acceptLock) {
            rejectIfShutdown()
            tasks.add(command)
            queuedCount++
        }
        drainIfIdle()
    }

    override fun shutdown() {
        var failure: Throwable? = null
        if (lockForShutdown()) {
            try {
                failure = capture { runTasks() }
                synchronized(acceptLock) {
                    shutdown = true
                }
                failure = combine(failure, capture { runTasks() })
            } finally {
                drainLock.unlock()
            }
        } else {
            // the thread draining runs what is left, whatever the mode, now the executor is shut down
            synchronized(acceptLock) {
                shutdown = true
            }
        }
        // a thread that stopped draining just before the flag was set left the rest
        failure = combine(failure, capture { drainIfIdle() })
        failure?.let { throw it }
    }

    override fun shutdownNow(): MutableList<Runnable> {
        // emptied under the lock drainers take tasks with, so a task is either returned or run, and none is taken from the queue
        // once this returns; one already taken may still be running
        return synchronized(acceptLock) {
            shutdown = true
            val remainingTasks = tasks.toMutableList()
            tasks.clear()
            takenCount = queuedCount
            remainingTasks
        }
    }

    override fun isShutdown(): Boolean {
        return shutdown
    }

    override fun isTerminated(): Boolean = shutdown && tasks.isEmpty() && !drainLock.isLocked

    override fun awaitTermination(timeout: Long, unit: TimeUnit?): Boolean = throw UnsupportedOperationException()

    /**
     * Waits a while for a thread running tasks, as callers rely on a shutdown running what is queued before it returns, but not
     * for ever: a caller holding a lock the running task needs would deadlock, so that thread then runs the rest instead.
     */
    private fun lockForShutdown(): Boolean {
        if (drainLock.tryLock()) {
            return true
        }
        return try {
            drainLock.tryLock(shutdownWaitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * Runs [action] holding the drain lock, waiting for a thread running tasks. The wait is bounded so that a running task that
     * waits on the test thread fails the test with a reason rather than hanging it, and an interrupt doesn't cut it short.
     */
    private inline fun withDrainLock(action: () -> Unit) {
        check(lockWithin(testWaitMs)) {
            "Another thread is still running a task of this executor"
        }
        var failure = try {
            capture(action)
        } finally {
            drainLock.unlock()
        }
        // what another thread queued while this one held the lock, which that thread left to this one
        failure = combine(failure, capture { drainIfIdle() })
        failure?.let { throw it }
    }

    private fun lockWithin(timeoutMs: Long): Boolean {
        if (drainLock.tryLock()) {
            return true
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = false
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) {
                    return false
                }
                try {
                    if (drainLock.tryLock(remaining, TimeUnit.NANOSECONDS)) {
                        return true
                    }
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * Runs the queued tasks unless they are blocked or another thread is running them, in which case that thread runs these too.
     * The queue is checked again after unlocking for a task queued by a thread that found this one draining.
     */
    private fun drainIfIdle() {
        var failure: Throwable? = null
        while (unblocked && tasks.isNotEmpty() && drainLock.tryLock()) {
            try {
                failure = combine(failure, capture { runTasks { unblocked } })
            } finally {
                drainLock.unlock()
            }
        }
        failure?.let { throw it }
    }

    /**
     * Runs queued tasks in order until [limit] have run, the queue is empty or [proceed] is false. A task
     * that throws doesn't stop the rest; the first failure is rethrown once they have run, with the later ones suppressed.
     */
    private fun runTasks(limit: Int = Int.MAX_VALUE, proceed: () -> Boolean = { true }) {
        var failure: Throwable? = null
        var remaining = limit
        while (remaining > 0) {
            // checked and taken under the lock that blocking mode flips and shutdownNow empties the queue with
            val task = synchronized(acceptLock) {
                if (proceed()) tasks.poll()?.also { takenCount++ } else null
            } ?: break
            remaining--
            failure = combine(failure, capture { task.run() })
        }
        failure?.let { throw it }
    }

    private inline fun capture(action: () -> Unit): Throwable? = try {
        action()
        null
    } catch (exc: Throwable) {
        exc
    }

    private fun combine(first: Throwable?, next: Throwable?): Throwable? = when {
        first == null -> next
        next != null && next !== first -> first.apply { addSuppressed(next) }
        else -> first
    }

    private fun rejectIfShutdown() {
        if (isShutdown) {
            throw RejectedExecutionException()
        }
    }

    private companion object {
        const val SHUTDOWN_WAIT_MS: Long = 5_000L
        const val TEST_WAIT_MS: Long = 30_000L
    }
}
