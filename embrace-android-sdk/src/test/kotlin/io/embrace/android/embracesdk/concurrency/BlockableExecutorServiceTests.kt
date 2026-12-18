package io.embrace.android.embracesdk.concurrency

import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class BlockableExecutorServiceTests {

    private lateinit var executorService: BlockableExecutorService
    private var tasksExecuted = 0
    private val task = { tasksExecuted++ }
    private val ranTasks = CopyOnWriteArrayList<String>()
    private val release = CountDownLatch(1)

    @Before
    fun setup() {
        executorService = BlockableExecutorService(blockingMode = true)
    }

    @After
    fun tearDown() {
        tasksExecuted = 0
    }

    @Test
    fun `test executor executes on the current thread`() {
        var executorRunThread: Thread? = null
        executorService.submit {
            executorRunThread = Thread.currentThread()
        }
        executorService.runNext()
        assertEquals(Thread.currentThread(), executorRunThread)
    }

    @Test
    fun `test tasks blocked until told to run`() {
        repeat(3) {
            executorService.submit(task)
        }

        assertEquals(0, tasksExecuted)
        assertEquals(3, executorService.tasksBlockedCount())
        executorService.runNext()
        assertEquals(1, tasksExecuted)
        assertEquals(2, executorService.tasksBlockedCount())
        executorService.runCurrentlyBlocked()
        assertEquals(3, tasksExecuted)
        assertEquals(0, executorService.tasksBlockedCount())
    }

    @Test
    fun `test tasks queued while unblocked tasks are running will not run`() {
        repeat(3) {
            executorService.submit {
                tasksExecuted++
                executorService.submit(task)
            }
        }

        executorService.runCurrentlyBlocked()
        assertEquals(3, tasksExecuted)
        assertEquals(3, executorService.tasksBlockedCount())
        executorService.runCurrentlyBlocked()
        assertEquals(6, tasksExecuted)
        assertEquals(0, executorService.tasksBlockedCount())
    }

    @Test
    fun `tasks run immediately on the current thread in non-blocking mode`() {
        val nonBlockingModeExecutor = BlockableExecutorService(blockingMode = false)
        var executorRunThread: Thread? = null
        nonBlockingModeExecutor.submit {
            executorRunThread = Thread.currentThread()
        }
        assertEquals(Thread.currentThread(), executorRunThread)
    }

    @Test
    fun `tasks currently blocked run immediately when switching to non-blocking mode`() {
        executorService.submit(task)
        assertEquals(0, tasksExecuted)
        assertEquals(1, executorService.tasksBlockedCount())
        executorService.blockingMode = false
        assertEquals(1, tasksExecuted)
        assertEquals(0, executorService.tasksBlockedCount())
    }

    @Test
    fun `tasks blocked after enabling blocking mode`() {
        val executor = BlockableExecutorService()
        executor.submit(task)
        assertEquals(1, tasksExecuted)
        executor.blockingMode = true
        executor.submit(task)
        assertEquals(1, tasksExecuted)
        executor.runNext()
        assertEquals(2, tasksExecuted)
    }

    @Test
    fun `test shutdown`() {
        repeat(3) {
            executorService.submit {
                tasksExecuted++
                executorService.submit(task)
            }
        }

        executorService.shutdown()
        assertEquals(6, tasksExecuted)
        assertTrue(executorService.isShutdown)
        assertTrue(executorService.isTerminated)

        assertThrows(RejectedExecutionException::class.java) {
            executorService.submit {}
        }

        assertThrows(RejectedExecutionException::class.java) {
            executorService.runCurrentlyBlocked()
        }

        assertThrows(RejectedExecutionException::class.java) {
            executorService.runNext()
        }
    }

    @Test
    fun `test shutdownNow`() {
        repeat(3) {
            executorService.submit(task)
        }

        val remainingTasks = executorService.shutdownNow()
        assertEquals(3, remainingTasks.size)
        assertEquals(0, tasksExecuted)
        assertTrue(executorService.isShutdown)
        assertTrue(executorService.isTerminated)
    }

    @Test
    fun `a task submitted during a batch is not run in it when a running task takes others itself`() {
        executorService.execute {
            ranTasks.add("first")
            executorService.runNext()
            executorService.execute { ranTasks.add("submitted during the batch") }
        }
        executorService.execute { ranTasks.add("second") }
        executorService.runCurrentlyBlocked()

        assertEquals(listOf("first", "second"), ranTasks)
        assertEquals(1, executorService.tasksBlockedCount())
    }

    @Test
    fun `a task submitted as blocking mode is switched off runs exactly once`() {
        repeat(2_000) {
            val executor = BlockableExecutorService(blockingMode = true)
            val runs = AtomicInteger()
            val start = CyclicBarrier(2)
            val unblocker = thread {
                start.await()
                executor.blockingMode = false
            }
            val submitter = thread {
                start.await()
                executor.execute { runs.incrementAndGet() }
            }
            unblocker.join(5_000)
            submitter.join(5_000)

            assertEquals(1, runs.get())
            assertEquals(0, executor.tasksBlockedCount())
        }
    }

    /**
     * A shutdown runs what is queued before it returns, which tests rely on to land pending writes, so it waits for a thread
     * running tasks rather than running a queued task beside the one still running.
     */
    @Test
    fun `a shutdown while another thread runs a blocked task waits for it and then runs every task still queued`() {
        executorService.submit { awaitThenAdd("first") }
        executorService.submit { ranTasks.add("second") }
        val runner = thread { executorService.runNext() }
        awaitState(runner, Thread.State.TIMED_WAITING)
        val stopper = thread { executorService.shutdown() }
        try {
            awaitState(stopper, Thread.State.TIMED_WAITING)
            assertEquals(emptyList<String>(), ranTasks)
        } finally {
            release.countDown()
        }
        stopper.join(5_000)
        runner.join(5_000)

        assertFalse(stopper.isAlive)
        assertFalse(runner.isAlive)
        assertEquals(listOf("first", "second"), ranTasks)
        assertTrue(executorService.isTerminated)
    }

    @Test
    fun `steady submissions while another thread drains do not hold off switching to blocking mode`() {
        val executor = BlockableExecutorService(blockingMode = false, testWaitMs = 2_000, shutdownWaitMs = 2_000)
        val drainer = thread { executor.execute { awaitThenAdd("first") } }
        awaitState(drainer, Thread.State.TIMED_WAITING)
        val submitting = AtomicBoolean(true)
        // each task takes longer than the gap between submissions, so the queue never empties
        val submitter = thread {
            while (submitting.get()) {
                executor.execute {
                    Thread.sleep(2)
                    ranTasks.add("steady")
                }
                Thread.sleep(1)
            }
        }
        var switchFailure: Throwable? = null
        var ranWhenBlocked = -1
        try {
            waitUntilConditionMet(waitTimeMs = 5_000, dataProvider = { executor.tasksBlockedCount() }, condition = { it > 0 })
            val blocker = thread { switchFailure = runCatching { executor.blockingMode = true }.exceptionOrNull() }
            try {
                awaitState(blocker, Thread.State.TIMED_WAITING)
            } finally {
                release.countDown()
            }
            blocker.join(5_000)
            assertFalse(blocker.isAlive)
            ranWhenBlocked = ranTasks.size
            Thread.sleep(50)
        } finally {
            submitting.set(false)
            submitter.join(5_000)
        }
        drainer.join(5_000)

        assertEquals(null, switchFailure)
        assertTrue(executor.blockingMode)
        assertEquals(ranWhenBlocked, ranTasks.size)
        assertTrue(executor.tasksBlockedCount() > 0)
    }

    /**
     * A running task can take tasks itself, as a scheduled task that falls due again does, so switching to blocking mode runs
     * the tasks accepted before it by position in the queue, not by how many it counted.
     */
    @Test
    fun `switching to blocking mode leaves blocked a task submitted after it when another takes the earlier ones`() {
        val executor = BlockableExecutorService(blockingMode = false)
        val drainer = thread {
            executor.execute {
                awaitThenAdd("first")
                executor.runNext()
            }
        }
        awaitState(drainer, Thread.State.TIMED_WAITING)
        executor.execute { ranTasks.add("second") }
        val blocker = thread { executor.blockingMode = true }
        try {
            awaitState(blocker, Thread.State.TIMED_WAITING)
            executor.execute { ranTasks.add("after the switch") }
        } finally {
            release.countDown()
        }
        blocker.join(5_000)
        drainer.join(5_000)

        assertFalse(blocker.isAlive)
        assertEquals(listOf("first", "second"), ranTasks)
        assertEquals(1, executor.tasksBlockedCount())
    }

    @Test
    fun `concurrent switches to blocking mode each return only after the tasks queued before them have run`() {
        val executor = BlockableExecutorService(blockingMode = false)
        val drainer = thread { executor.execute { awaitThenAdd("first") } }
        awaitState(drainer, Thread.State.TIMED_WAITING)
        executor.execute { ranTasks.add("second") }
        val ranWhenSwitched = CopyOnWriteArrayList<List<String>>()
        val switchers = List(2) {
            thread {
                executor.blockingMode = true
                ranWhenSwitched.add(ranTasks.toList())
            }
        }
        try {
            switchers.forEach { awaitState(it, Thread.State.TIMED_WAITING) }
        } finally {
            release.countDown()
        }
        switchers.forEach { it.join(5_000) }
        drainer.join(5_000)

        assertEquals(List(2) { listOf("first", "second") }, ranWhenSwitched)
    }

    @Test
    fun `an interrupted thread still waits for another thread running tasks and keeps its interrupt`() {
        executorService.execute { awaitThenAdd("first") }
        executorService.execute { ranTasks.add("second") }
        val runner = thread { executorService.runNext() }
        awaitState(runner, Thread.State.TIMED_WAITING)
        executorService.execute { executorService.execute { ranTasks.add("follow-up") } }
        var stillInterrupted = false
        val waiter = thread {
            Thread.currentThread().interrupt()
            executorService.runCurrentlyBlocked()
            stillInterrupted = Thread.currentThread().isInterrupted
            // the lock is free now, so an interrupted shutdown still runs what is queued before shutting down
            executorService.shutdown()
        }
        try {
            awaitState(waiter, Thread.State.TIMED_WAITING)
            assertEquals(emptyList<String>(), ranTasks)
        } finally {
            release.countDown()
        }
        waiter.join(5_000)
        runner.join(5_000)

        assertFalse(waiter.isAlive)
        assertTrue(stillInterrupted)
        assertEquals(listOf("first", "second", "follow-up"), ranTasks)
        assertTrue(executorService.isTerminated)
    }

    @Test
    fun `an interrupted shutdown does not wait for another thread running tasks and leaves the rest to it`() {
        executorService.submit { awaitThenAdd("first") }
        executorService.submit { ranTasks.add("second") }
        val runner = thread { executorService.runNext() }
        awaitState(runner, Thread.State.TIMED_WAITING)
        var stillInterrupted = false
        val stopper = thread {
            Thread.currentThread().interrupt()
            executorService.shutdown()
            stillInterrupted = Thread.currentThread().isInterrupted
        }
        try {
            stopper.join(1_000)
            assertFalse(stopper.isAlive)
            assertTrue(stillInterrupted)
            assertEquals(emptyList<String>(), ranTasks)
        } finally {
            release.countDown()
        }
        runner.join(5_000)

        assertEquals(listOf("first", "second"), ranTasks)
        assertTrue(executorService.isTerminated)
    }

    @Test
    fun `waits for another thread running tasks give up after their bound`() {
        val executor = BlockableExecutorService(blockingMode = true, testWaitMs = 100, shutdownWaitMs = 100)
        executor.execute { awaitThenAdd("first") }
        executor.execute { ranTasks.add("second") }
        val runner = thread { executor.runNext() }
        try {
            awaitState(runner, Thread.State.TIMED_WAITING)
            val thrown = assertThrows(IllegalStateException::class.java) { executor.runCurrentlyBlocked() }
            assertEquals("Another thread is still running a task of this executor", thrown.message)
            executor.shutdown()
            assertEquals(emptyList<String>(), ranTasks)
        } finally {
            release.countDown()
        }
        runner.join(5_000)

        assertFalse(runner.isAlive)
        assertEquals(listOf("first", "second"), ranTasks)
        assertTrue(executor.isTerminated)
    }

    @Test
    fun `shutdownNow while another thread runs a blocked task returns the rest without running them`() {
        val second = Runnable { ranTasks.add("second") }
        executorService.execute { awaitThenAdd("first") }
        executorService.execute(second)
        val runner = thread { executorService.runNext() }
        awaitState(runner, Thread.State.TIMED_WAITING)

        val remaining = try {
            executorService.shutdownNow()
        } finally {
            release.countDown()
        }
        runner.join(5_000)

        assertFalse(runner.isAlive)
        assertEquals(listOf(second), remaining)
        assertEquals(listOf("first"), ranTasks)
    }

    @Test
    fun `a task that throws does not stop the tasks queued after it`() {
        executorService.execute(failingTask("first"))
        executorService.execute { ranTasks.add("second") }
        executorService.execute(failingTask("also failed"))
        val thrown = assertThrows(IllegalStateException::class.java) { executorService.runCurrentlyBlocked() }
        assertEquals("first", thrown.message)
        assertEquals(listOf("also failed"), thrown.suppressed.map { it.message })
        assertEquals(listOf("second"), ranTasks)

        executorService.execute(failingTask("third"))
        executorService.execute { ranTasks.add("fourth") }
        assertThrows(IllegalStateException::class.java) { executorService.shutdown() }
        assertEquals(listOf("second", "fourth"), ranTasks)
        assertTrue(executorService.isTerminated)
    }

    private fun awaitState(thread: Thread, state: Thread.State) {
        waitUntilConditionMet(
            waitTimeMs = 5_000,
            dataProvider = { thread.state },
            condition = { it == state },
        )
    }

    private fun failingTask(message: String) = Runnable { throw IllegalStateException(message) }

    private fun awaitThenAdd(name: String) {
        release.await(5, TimeUnit.SECONDS)
        ranTasks.add(name)
    }
}
