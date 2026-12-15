package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import android.os.Looper
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeThreadBlockageListener
import io.embrace.android.embracesdk.internal.config.resolved.ThreadBlockageConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

private const val BASELINE_MS = 1500000000L

internal class BlockedThreadDetectorTest {

    private lateinit var detector: BlockedThreadDetector
    private lateinit var clock: FakeClock
    private lateinit var listener: FakeThreadBlockageListener
    private lateinit var watchdogThread: AtomicReference<Thread>
    private lateinit var watchdogExecutorService: BlockingScheduledExecutorService
    private lateinit var errorHandler: ErrorHandler
    private lateinit var looper: Looper
    private val config = ThreadBlockageConfig()

    @Before
    fun setUp() {
        watchdogThread = AtomicReference(Thread.currentThread())
        clock = FakeClock(BASELINE_MS)
        watchdogExecutorService = BlockingScheduledExecutorService(clock)
        errorHandler = FakeErrorHandler()
        looper = mockk {
            every { thread } returns Thread.currentThread()
        }
        listener = FakeThreadBlockageListener()
        detector = BlockedThreadDetector(
            watchdogWorker = BackgroundWorker(watchdogExecutorService),
            clock = clock,
            looper = mockk {
                every { thread } returns Thread.currentThread()
            },
            blockedDurationThreshold = config.minDurationMs,
            intervalMs = config.sampleIntervalMs,
            errorHandler = errorHandler,
            listener = listener,
        )
    }

    @Test
    fun testShouldSampleBlockedThread() {
        detector.onMonitorThreadInterval(-23409)
        assertEquals(0, listener.intervalCount)

        detector.onMonitorThreadInterval(0)
        assertEquals(0, listener.intervalCount)

        detector.onMonitorThreadInterval(BASELINE_MS)
        assertEquals(0, listener.intervalCount)

        detector.onMonitorThreadInterval(BASELINE_MS - 23409)
        assertEquals(0, listener.intervalCount)

        detector.onMonitorThreadInterval(BASELINE_MS + 50)
        assertEquals(0, listener.intervalCount)

        detector.onMonitorThreadInterval(BASELINE_MS + 1001)
        assertEquals(1, listener.intervalCount)

        detector.onMonitorThreadInterval(BASELINE_MS + 5000)
        assertEquals(2, listener.intervalCount)

        detector.onMonitorThreadInterval(BASELINE_MS + 30000)
        assertEquals(3, listener.intervalCount)
    }

    @Test
    fun testListenerFired() {
        val now = BASELINE_MS + 3000
        clock.setCurrentTime(now)
        detector.onMonitorThreadInterval(BASELINE_MS + 2000)
        assertEquals(1, listener.intervalCount)
    }

    @Test
    fun testSampleBackoff() {
        val now = BASELINE_MS + 2000
        clock.setCurrentTime(now)
        detector.start()
        detector.onMonitorThreadInterval(now + 10)
        assertEquals(0, listener.intervalCount)
    }

    @Test
    fun testStartDoubleCall() {
        detector.start()

        assertEquals(1, watchdogExecutorService.submitCount)
        watchdogExecutorService.runCurrentlyBlocked()
        clock.tick(10L)

        // double-start should not schedule anything
        detector.start()
        watchdogExecutorService.runCurrentlyBlocked()
        assertEquals(1, watchdogExecutorService.submitCount)
    }

    @Test
    fun `start after close schedules nothing`() {
        detector.close()
        detector.start()
        watchdogExecutorService.runCurrentlyBlocked()
        assertEquals(0, watchdogExecutorService.scheduledTasksCount())
    }

    @Test
    fun `blockage spanning stop and start ends with unblocked event`() {
        detector.start()
        val blockedAt = BASELINE_MS + 3000
        clock.setCurrentTime(blockedAt)
        detector.onMonitorThreadInterval(blockedAt)

        detector.stop()
        clock.setCurrentTime(blockedAt + 1000)
        detector.start()

        val recoveredAt = blockedAt + 1100
        detector.onTargetThreadProcessedMessage(recoveredAt)

        assertEquals(
            listOf(ThreadBlockageEvent.Blocked to BASELINE_MS, ThreadBlockageEvent.Unblocked to recoveredAt),
            listener.events.filter { it.first != ThreadBlockageEvent.BlockedInterval },
        )
    }

    @Test
    fun `starting monitoring thread twice does not result in multiple recurring tasks`() {
        repeat(2) {
            detector.start()
            watchdogExecutorService.runCurrentlyBlocked()
            assertEquals(1, watchdogExecutorService.scheduledTasksCount())
        }
    }
}
