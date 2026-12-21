package io.embrace.android.embracesdk.fakes.injection

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPool
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import java.util.concurrent.atomic.AtomicReference

class FakeWorkerThreadPool(
    fakeInitServices: TestInitServices = TestInitServices(otelSdkMode = OtelSdkMode.COMPAT),
    threadBlockageMonitoringThread: Thread? = null,
    testWorkers: List<Worker.Background> = emptyList(),
    private val testPriorityWorker: Worker.Priority? = null,
    private val base: WorkerThreadPool = WorkerThreadPoolImpl(fakeInitServices.errorHandler),
) : WorkerThreadPool by base {

    val executorClock: FakeClock = fakeInitServices.getFakeClock() ?: FakeClock()
    val priorityWorkerExecutor: BlockingScheduledExecutorService =
        BlockingScheduledExecutorService(fakeClock = executorClock)

    private val workerExecutors: Map<Worker.Background, BlockingScheduledExecutorService> =
        testWorkers.associateWith { BlockingScheduledExecutorService(fakeClock = executorClock) }
    private val workers: Map<Worker.Background, BackgroundWorker> =
        workerExecutors.mapValues { (_, exec) -> BackgroundWorker(exec) }

    /** Returns the [BlockingScheduledExecutorService] for [worker]; throws if [worker] is not faked. */
    fun executorFor(worker: Worker.Background): BlockingScheduledExecutorService =
        checkNotNull(workerExecutors[worker]) { "Worker $worker is not faked." }

    private val priorityWorker = PriorityWorker<Any>(priorityWorkerExecutor)
    private val threadBlockageWatchdogThreadRef: AtomicReference<Thread> = if (threadBlockageMonitoringThread == null) {
        base.threadBlockageMonitorThread
    } else {
        AtomicReference(threadBlockageMonitoringThread)
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> =
        if (worker == testPriorityWorker) {
            priorityWorker as PriorityWorker<T>
        } else {
            base.priorityWorker(worker)
        }

    override fun backgroundWorker(worker: Worker.Background): BackgroundWorker =
        workers[worker] ?: base.backgroundWorker(worker)

    override val threadBlockageMonitorThread: AtomicReference<Thread> = threadBlockageWatchdogThreadRef

    // faked workers drop what a real worker's close drops, but stay open: tests drive the work queued before a disable after
    // the SDK has closed the pool. Every worker queues its due tasks before any cancels the rest, so delayed work a due task
    // schedules on another worker is dropped too. The priority worker takes no delayed work, so it has nothing to drop.
    // Each worker is checked as it is reached, since a due task can shut another down
    override fun close() {
        base.close()
        workerExecutors.values.forEach { if (!it.isShutdown) it.queueDueTasks() }
        workerExecutors.values.forEach { if (!it.isShutdown) it.cancelPendingTasks() }
    }
}
