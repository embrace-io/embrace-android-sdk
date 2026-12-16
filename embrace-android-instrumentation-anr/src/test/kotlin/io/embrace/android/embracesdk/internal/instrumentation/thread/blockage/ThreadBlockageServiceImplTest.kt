package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.concurrency.SingleThreadTestScheduledExecutor
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class ThreadBlockageServiceImplTest {

    private lateinit var watchdogExecutorService: SingleThreadTestScheduledExecutor

    @Rule
    @JvmField
    val rule = ThreadBlockageServiceRule(
        scheduledExecutorSupplier = {
            watchdogExecutorService = SingleThreadTestScheduledExecutor()
            watchdogExecutorService
        },
    )

    private val spans: List<FakeSpanToken>
        get() = rule.args.destination.createdSpans

    @Before
    fun setUp() {
        watchdogExecutorService.reset()
    }

    @After
    fun tearDown() {
        watchdogExecutorService.shutdown()
        watchdogExecutorService.awaitTermination(1L, TimeUnit.SECONDS)
        assertFalse(watchdogExecutorService.executing.get())
    }

    @Test
    fun `a blockage in progress is recorded in each session part`() {
        with(rule) {
            clock.setCurrentTime(1000)
            createThreadBlockageInterval(complete = false)
            clock.setCurrentTime(4000)
            service.onPreSessionEnd()
            service.onPostSessionChange()
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            clock.setCurrentTime(9000)
            service.onPreSessionEnd()

            assertEquals(listOf(1000L, 1000L), spans.map { it.startTimeMs })
            assertEquals(listOf(4000L, 9000L), spans.map { it.endTimeMs })
        }
    }

    @Test
    fun `a blockage in progress during a crash is recorded when the session part ends`() {
        with(rule) {
            clock.setCurrentTime(1000)
            repeat(2) { createThreadBlockageInterval() }
            createThreadBlockageInterval(complete = false)
            service.handleCrash("crash-id")
            clock.tick(500)
            service.onPreSessionEnd()
            assertEquals(3, spans.size)
            assertEquals(clock.now(), spans.last().endTimeMs)
        }
    }

    @Test
    fun `a blockage in progress over background and foreground stays on the same span`() {
        with(rule) {
            clock.setCurrentTime(1000)
            createThreadBlockageInterval(complete = false)
            clock.setCurrentTime(7000)
            watchdogExecutorService.submit {
                service.onBackground()
                service.onForeground()
                service.onBackground()
            }.get(1L, TimeUnit.SECONDS)

            assertEquals(1000L, spans.single().startTimeMs)
            assertTrue(spans.single().isRecording())
        }
    }

    @Test
    fun testIntervalStartAndEndTimes() {
        with(rule) {
            val startTs = 15020000L
            val inProgressTs = 15021500L
            val endTs = 15023000L
            clock.setCurrentTime(startTs)

            blockedThreadDetector.onMonitorThreadInterval(startTs)
            blockedThreadDetector.onTargetThreadProcessedMessage(startTs)
            blockedThreadDetector.onMonitorThreadInterval(inProgressTs)
            blockedThreadDetector.onTargetThreadProcessedMessage(endTs)

            val span = spans.single()
            assertEquals(startTs, span.startTimeMs)
            assertEquals(endTs, span.endTimeMs)
        }
    }

    @Test
    fun `test state is reset when onForeground is executed to prevent false positive`() {
        val startTs = 15020000L
        val endTs = 15023000L
        with(rule) {
            clock.setCurrentTime(startTs)
            service.onForeground()
            service.onBackground()
            clock.setCurrentTime(endTs)
            service.onForeground()
            // Since Looper is a mock, we execute this operation to
            // ensure onMainThreadUnblocked runs and lastTargetThreadResponseMs gets updated
            blockedThreadDetector.onTargetThreadProcessedMessage(clock.now())
            assertTrue(spans.isEmpty())
        }
    }

    @Test
    fun testBelowThreadBlockageThreshold() {
        with(rule) {
            clock.setCurrentTime(0)
            blockedThreadDetector.onMonitorThreadInterval(700)
            blockedThreadDetector.onMonitorThreadInterval(70000)
            assertTrue(spans.isEmpty())
        }
    }

    @Test
    fun testAboveThreadBlockageThreshold() {
        with(rule) {
            val now = 100L
            listOf(500, 1000, 2001, 10000).forEach {
                clock.setCurrentTime(now + it)
                blockedThreadDetector.onMonitorThreadInterval(now + it)
            }

            assertEquals(
                listOf(now + 1000, now + 2001, now + 10000),
                spans.single().sampleTimesMs(),
            )
        }
    }

    @Test
    fun `close stops monitoring and foregrounding does not restart it`() {
        with(rule) {
            watchdogExecutorService.submit {
                service.startCapture()
                service.close()
                service.onForeground()
            }.get(1L, TimeUnit.SECONDS)
            assertTrue(watchdogExecutorService.queue.all { (it as Future<*>).isCancelled })
        }
    }

    private fun ThreadBlockageServiceRule<*>.createThreadBlockageInterval(duration: Long = 1000, complete: Boolean = true) {
        stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
        stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())

        if (complete) {
            clock.tick(duration)
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
        }
    }
}
