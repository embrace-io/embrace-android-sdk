package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.concurrency.SingleThreadTestScheduledExecutor
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.lang.Thread.currentThread
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Red-team cases for the thread-blockage service, sampler and span cache together that no SDK test covers.
 * Belongs beside ThreadBlockageServiceImplTest.
 *
 * Run: ./gradlew :embrace-android-instrumentation-anr:testReleaseUnitTest --tests "*ThreadBlockageServiceRedTeamTest"
 */
internal class ThreadBlockageServiceRedTeamTest {

    private lateinit var watchdogExecutorService: SingleThreadTestScheduledExecutor

    @Rule
    @JvmField
    val rule = ThreadBlockageServiceRule(
        scheduledExecutorSupplier = {
            watchdogExecutorService = SingleThreadTestScheduledExecutor()
            watchdogExecutorService
        },
    )

    @Before
    fun setUp() {
        watchdogExecutorService.reset()
        watchdogExecutorService.submit { rule.watchdogMonitorThread.set(currentThread()) }.get(1L, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        watchdogExecutorService.shutdown()
        watchdogExecutorService.awaitTermination(1L, TimeUnit.SECONDS)
    }

    private fun ThreadBlockageServiceRule<*>.blockage(duration: Long = 1000, complete: Boolean = true) {
        stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
        stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
        if (complete) {
            clock.tick(duration)
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
            clock.tick(10)
        }
    }

    @Test
    fun `C13 case 9 - a blockage in progress across a part change is recorded in both parts with the part's own end`() {
        with(rule) {
            clock.setCurrentTime(1000)
            blockage(complete = false)
            clock.setCurrentTime(4000)
            service.record()
            service.onPostSessionChange()
            clock.setCurrentTime(9000)
            service.record()

            val spans = args.destination.createdSpans
            assertEquals(2, spans.size)
            assertEquals(1000L, spans[0].startTimeMs)
            assertEquals(4000L, spans[0].endTimeMs)
            assertEquals(1000L, spans[1].startTimeMs)
            assertEquals(9000L, spans[1].endTimeMs)
        }
    }

    @Test
    fun `C13 case 10 - an interval that completes after the sampler's part change is not shown with stale spans`() {
        with(rule) {
            repeat(3) { blockage() }
            val previousPart = service.snapshotSpans().map { it.spanId }.toSet()

            // the order ThreadBlockageServiceImpl.onPostSessionChange leaves open: the sampler has dropped the
            // previous part's intervals, the watchdog warms the cache, and only then is the cache cleared
            stacktraceSampler.onPostSessionChange()
            service.onIntervalCompleted()
            service.onPostSessionChange()

            assertTrue(service.snapshotSpans().isEmpty())
            blockage()
            val next = service.snapshotSpans()
            assertEquals(1, next.size)
            assertTrue(next.single().spanId !in previousPart)
        }
    }

    @Test
    fun `C13 case 13 - the hard limit of 100 intervals holds through the cache and a later blockage shows only while in progress`() {
        with(rule) {
            val mapsBefore = mapCount.get()
            repeat(101) { blockage() }
            assertEquals(100, service.snapshotSpans().size)
            // one mapping for each stored interval when it completes, and one more for each interval whose
            // samples were cleared: never a mapping for the dropped 101st
            assertTrue(mapCount.get() - mapsBefore <= 200)

            blockage(complete = false)
            assertEquals(101, service.snapshotSpans().size)
            clock.tick(3000)
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
            assertEquals(100, service.snapshotSpans().size)
        }
    }

    @Test
    fun `C13 case 14 - at most maxIntervalsPerSession cached spans keep their events`() {
        with(rule) {
            repeat(config.maxIntervalsPerSession * 3) { blockage(duration = 1000L + it) }
            val spans = service.snapshotSpans()
            assertEquals(config.maxIntervalsPerSession * 3, spans.size)
            assertEquals(config.maxIntervalsPerSession, spans.count { !it.events.isNullOrEmpty() })
            assertEquals(
                config.maxIntervalsPerSession * 2,
                spans.count { span ->
                    span.attributes?.any {
                        it.key == EmbAnrAttributes.INTERVAL_CODE && it.data == ThreadBlockageInterval.CODE_SAMPLES_CLEARED.toString()
                    } == true
                },
            )
        }
    }

    @Test
    fun `C13 case 16 - record after handleCrash and after close still records cached and in-progress intervals`() {
        with(rule) {
            clock.setCurrentTime(1000)
            repeat(2) { blockage() }
            blockage(complete = false)
            service.handleCrash("crash-id")
            clock.tick(500)
            service.record()
            assertEquals(3, args.destination.createdSpans.size)
            assertEquals(clock.now(), args.destination.createdSpans.last().endTimeMs)

            watchdogExecutorService.submit { service.close() }.get(1L, TimeUnit.SECONDS)
            service.record()
            assertEquals(6, args.destination.createdSpans.size)
        }
    }

    @Test
    fun `C13 case 16 - snapshotSpans before startCapture is empty`() {
        with(rule) {
            assertTrue(service.snapshotSpans().isEmpty())
        }
    }

    @Test
    fun `C13 case 17 - a blockage in progress over background and foreground keeps its ids and current end time`() {
        with(rule) {
            clock.setCurrentTime(1000)
            blockage(complete = false)
            val before = service.snapshotSpans().single()

            // the clock moves before the detector restarts, so its own heartbeat sees a responsive thread
            clock.setCurrentTime(7000)
            watchdogExecutorService.submit {
                service.onBackground()
                service.onForeground()
                service.onBackground()
            }.get(1L, TimeUnit.SECONDS)

            val after = service.snapshotSpans().single()
            assertEquals(before.spanId, after.spanId)
            assertEquals(1000L, after.startTimeNanos?.nanosToMillis())
            assertEquals(7000L, after.endTimeNanos?.nanosToMillis())
            assertEquals(
                7000L,
                after.attributes?.single { it.key == EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO }?.data?.toLong()?.nanosToMillis(),
            )
        }
    }

    @Test
    fun `C13 case 18 - record gives the in-progress interval the current last known time after an earlier snapshot`() {
        with(rule) {
            clock.setCurrentTime(1000)
            blockage(complete = false)
            service.snapshotSpans()
            clock.setCurrentTime(6000)
            service.record()

            val span = args.destination.createdSpans.single()
            assertEquals(6000L, span.endTimeMs)
            assertEquals(
                6000L,
                span.attributes[EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO]?.toLong()?.nanosToMillis(),
            )
        }
    }

    /**
     * Finding: a snapshot taken while a blockage ends can hold that blockage twice. The sampler stores the completed
     * interval before it clears the in-progress one (ThreadBlockageSampler.kt:54-65), and
     * getThreadBlockageIntervals() (:77-90) reads both.
     */
    @Test
    fun `finding - a snapshot taken while a blockage ends never holds that blockage twice`() {
        val clock = FakeClock(0)
        val sampler = ThreadBlockageSampler(clock, currentThread(), 5, 80, 200)
        val duplicates = AtomicInteger()
        val stop = AtomicBoolean(false)
        val reader = thread {
            while (!stop.get()) {
                val starts = sampler.getThreadBlockageIntervals().map { it.startTime }
                if (starts.size != starts.toSet().size) {
                    duplicates.incrementAndGet()
                    stop.set(true)
                }
            }
        }
        var rounds = 0
        while (!stop.get() && rounds < 2_000_000) {
            rounds++
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now() + 2000)
            sampler.onPostSessionChange()
        }
        stop.set(true)
        reader.join()
        assertEquals("one blockage was returned as both completed and in progress after $rounds rounds", 0, duplicates.get())
    }

    @Test
    fun `C13 case 8 - ids differ between blockages`() {
        with(rule) {
            repeat(5) { blockage() }
            val ids = service.snapshotSpans().map { it.spanId }
            assertEquals(5, ids.toSet().size)
            assertNotEquals("0000000000000000", ids.first())
        }
    }
}
