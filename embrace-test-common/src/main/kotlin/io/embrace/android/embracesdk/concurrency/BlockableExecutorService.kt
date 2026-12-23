package io.embrace.android.embracesdk.concurrency

import org.jetbrains.annotations.TestOnly
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * An [ExecutorService] that can be set to a mode that blocks tasks from executing unless explicitly unblocked. In either mode,
 * when they run, they are executed on the current thread so their execution is predictable in tests.
 *
 * While blocking mode defaults to false, it can be instantiated in in blocking mode using the constructor parameter "blockingMode"
 * (and subsequently toggled using the [blockingMode] attribute). So by default, this executor behaves like
 * [com.google.common.util.concurrent.MoreExecutors.newDirectExecutorService] unless switched to blocking mode.
 *
 * In non-blocking mode a task runs on the thread that submits it, never through the queue, so no thread runs a task
 * another thread submitted and the tasks one thread submits in non-blocking mode run in that order. Two threads can run
 * tasks at once. While the tasks that waited in blocking mode are being run after it is switched off, a task submitted
 * meanwhile, by another thread or by one of the waiting tasks, runs at once, ahead of those still waiting, which can
 * include a task the same thread queued earlier.
 */
class BlockableExecutorService(blockingMode: Boolean = false) : AbstractExecutorService() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    private var shutdown = false

    @Volatile
    var blockingMode: Boolean = blockingMode
        set(value) {
            field = value
            if (!field) {
                runCurrentlyBlocked()
            }
        }

    /**
     * Unblock and run all submitted tasks. New submissions will NOT be run until explicitly told to after the current batch of tasks
     * are completed.
     */
    fun runCurrentlyBlocked() {
        rejectIfShutdown()
        var taskCount = tasks.size
        if (taskCount > 0) {
            var task = tasks.poll()

            while (task != null && taskCount > 0) {
                task.run()
                taskCount--
                if (taskCount > 0) {
                    task = tasks.poll()
                }
            }
        }
    }

    /**
     * Unblock and run one (1) submitted task at the head of the queue if it exists
     */
    fun runNext() {
        rejectIfShutdown()
        tasks.poll()?.run()
    }

    /**
     * Return the number of blocked tasks
     */
    fun tasksBlockedCount(): Int = tasks.size

    @TestOnly
    override fun execute(command: Runnable?) {
        checkNotNull(command)
        rejectIfShutdown()
        if (blockingMode) {
            tasks.add(command)
            // blocking mode can end between the check and the add, after the queue was drained
            if (!blockingMode && tasks.remove(command)) {
                command.run()
            }
        } else {
            // not through the queue, which another thread may be draining: it could take this task and run it while this
            // thread moves on to its next one
            command.run()
        }
    }

    override fun shutdown() {
        do {
            tasks.poll()?.run()
        } while (tasks.isNotEmpty())

        shutdown = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        shutdown = true
        val remainingTasks = tasks.toMutableList()
        tasks.clear()
        return remainingTasks
    }

    override fun isShutdown(): Boolean {
        return shutdown
    }

    override fun isTerminated(): Boolean = shutdown && tasks.isEmpty()

    override fun awaitTermination(timeout: Long, unit: TimeUnit?): Boolean = throw UnsupportedOperationException()

    private fun rejectIfShutdown() {
        if (isShutdown) {
            throw RejectedExecutionException()
        }
    }
}
