package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.concurrency.SingleThreadTestScheduledExecutor
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

internal class RedTeamThreadBlockageSpanCacheTest {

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
        watchdogExecutorService.submit { rule.watchdogMonitorThread.set(Thread.currentThread()) }
            .get(1L, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        watchdogExecutorService.shutdown()
        watchdogExecutorService.awaitTermination(1L, TimeUnit.SECONDS)
    }

    // C13 Edge Case 1: map(emptyList()) after populated cache empties cache
    @Test
    fun `map empty list clears cached entries`() {
        val clock = FakeClock(1000L)
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val interval = ThreadBlockageInterval(startTime = 1000L, endTime = 2000L)

        val first = cache.map(listOf(interval)).single()
        assertTrue(cache.map(emptyList()).isEmpty())
        val after = cache.map(listOf(interval)).single()

        assertNotSame(first, after)
        assertNotEquals(first.spanId, after.spanId)
    }

    // C13 Edge Case 2: duplicate startTime in one call gives second fresh ids and does not overwrite first
    @Test
    fun `two intervals with the same startTime map the second with fresh ids without storing it`() {
        val clock = FakeClock(1000L)
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val first = ThreadBlockageInterval(startTime = 1000L, endTime = 2000L)
        val second = ThreadBlockageInterval(startTime = 1000L, endTime = 2500L)

        val spans = cache.map(listOf(first, second))
        assertEquals(2, spans.size)
        assertNotEquals(spans[0].spanId, spans[1].spanId)

        val next = cache.map(listOf(first)).single()
        assertSame(spans[0], next)
    }

    // C13 Edge Case 3: reordered or dropped intervals preserve cached spans for retained entries
    @Test
    fun `reordered and dropped intervals reuse cached spans by startTime`() {
        val clock = FakeClock(1000L)
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val a = ThreadBlockageInterval(startTime = 1000L, endTime = 2000L)
        val b = ThreadBlockageInterval(startTime = 3000L, endTime = 4000L)
        val c = ThreadBlockageInterval(startTime = 5000L, endTime = 6000L)

        val initial = cache.map(listOf(a, b, c))
        val reordered = cache.map(listOf(c, a))
        assertEquals(2, reordered.size)
        assertSame(initial[2], reordered[0])
        assertSame(initial[0], reordered[1])
    }

    // C13 Edge Case 4: startTime 0, negative, or repeated after clock jump
    @Test
    fun `zero and negative startTimes are cached cleanly`() {
        val clock = FakeClock(0L)
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val neg = ThreadBlockageInterval(startTime = -100L, endTime = -50L)
        val zero = ThreadBlockageInterval(startTime = 0L, endTime = 100L)

        val first = cache.map(listOf(neg, zero))
        val second = cache.map(listOf(neg, zero))
        assertSame(first[0], second[0])
        assertSame(first[1], second[1])
    }

    // C13 Edge Case 5: mapper throwing leaves earlier cache contents intact
    @Test
    fun `mapper throwing preserves earlier cached spans`() {
        val clock = FakeClock(1000L)
        var fail = false
        val cache = ThreadBlockageSpanCache(clock, Random(1)) { interval, traceId, spanId ->
            if (fail) {
                throw OutOfMemoryError("oom")
            }
            mapIntervalToSpan(interval, clock, traceId, spanId)
        }
        val firstInterval = ThreadBlockageInterval(startTime = 1000L, endTime = 2000L)
        val secondInterval = ThreadBlockageInterval(startTime = 3000L, endTime = 4000L)
        val cached = cache.map(listOf(firstInterval)).single()

        fail = true
        try {
            cache.map(listOf(firstInterval, secondInterval))
            throw AssertionError("Expected OutOfMemoryError")
        } catch (_: OutOfMemoryError) {
            // expected
        }

        fail = false
        assertSame(cached, cache.map(listOf(firstInterval)).single())
    }

    // C13 Edge Cases 11 & 12: concurrent map() and clear() do not throw or corrupt state
    @Test
    fun `concurrent map and clear do not throw`() {
        val clock = FakeClock(1000L)
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val intervals = (1..20).map { i ->
            ThreadBlockageInterval(startTime = i * 1000L, endTime = i * 1000L + 500L)
        }
        val pool = Executors.newFixedThreadPool(3)
        val error = AtomicReference<Throwable?>()
        val done = CountDownLatch(3)
        try {
            repeat(2) {
                pool.submit {
                    try {
                        repeat(200) {
                            val res = cache.map(intervals)
                            assertEquals(intervals.size, res.size)
                        }
                    } catch (t: Throwable) {
                        error.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            pool.submit {
                try {
                    repeat(200) { cache.clear() }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(null, error.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // C13 Edge Case 13: hard limit of 100 completed intervals does not trigger onIntervalCompleted for 101st
    @Test
    fun `101st completed interval is not added and does not invoke onIntervalCompleted`() {
        val clock = FakeClock(1000L)
        val completedCallbacks = AtomicInteger()
        val sampler = ThreadBlockageSampler(
            clock = clock,
            targetThread = Thread.currentThread(),
            maxIntervalsPerSession = 5,
            maxSamplesPerInterval = 80,
            stacktraceFrameLimit = 100,
            onIntervalCompleted = { completedCallbacks.incrementAndGet() },
        )
        repeat(105) {
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            clock.tick(100)
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
        }
        assertEquals(100, sampler.getThreadBlockageIntervals().size)
        assertEquals(100, completedCallbacks.get())
    }

    // C13 Edge Case 14: maxIntervalsPerSession of 0 clears samples immediately without infinite loop
    @Test
    fun `maxIntervalsPerSession of zero clears samples on every completed interval`() {
        val clock = FakeClock(1000L)
        val cache = ThreadBlockageSpanCache(clock, Random(1))
        val sampler = ThreadBlockageSampler(
            clock = clock,
            targetThread = Thread.currentThread(),
            maxIntervalsPerSession = 0,
            maxSamplesPerInterval = 80,
            stacktraceFrameLimit = 100,
        )
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
        clock.tick(1000)
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())

        val span = cache.map(sampler.getThreadBlockageIntervals()).single()
        assertEquals(0, span.events?.size)
    }

    // C13 Edge Case 16: snapshotSpans before startCapture, record after handleCrash and close
    @Test
    fun `snapshotSpans before startCapture returns empty and record works after handleCrash and close`() {
        with(rule) {
            assertTrue(service.snapshotSpans().isEmpty())

            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            clock.tick(1000)
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())

            service.handleCrash("crash-1")
            service.record()
            assertEquals(1, args.destination.createdSpans.size)

            service.close()
            service.record()
            assertEquals(2, args.destination.createdSpans.size)
        }
    }

    // C13 Edge Case 18: record() with an in-progress interval matches cold mapping including lastKnownTime
    @Test
    fun `warmed record with in-progress interval matches unwarmed record`() {
        with(rule) {
            clock.setCurrentTime(1000L)
            lateinit var warmed: ThreadBlockageServiceImpl
            val sampler = ThreadBlockageSampler(
                clock = clock,
                targetThread = Thread.currentThread(),
                maxIntervalsPerSession = 5,
                maxSamplesPerInterval = 80,
                stacktraceFrameLimit = 100,
                onIntervalCompleted = { warmed.onIntervalCompleted() },
            )
            val warmedArgs = FakeInstrumentationArgs(mockk(), clock = clock)
            val coldArgs = FakeInstrumentationArgs(mockk(), clock = clock)
            warmed = ThreadBlockageServiceImpl(warmedArgs, blockedThreadDetector, worker, sampler, Random(42))
            val cold = ThreadBlockageServiceImpl(coldArgs, blockedThreadDetector, worker, sampler, Random(42))

            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            clock.tick(1000)
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())

            // In-progress interval
            clock.tick(500)
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            clock.tick(750)

            warmed.record()
            cold.record()

            val w = warmedArgs.destination.createdSpans
            val c = coldArgs.destination.createdSpans
            assertEquals(2, w.size)
            assertEquals(c.map { it.attributes }, w.map { it.attributes })
            assertEquals(c.map { it.endTimeMs }, w.map { it.endTimeMs })
            assertEquals(clock.now().millisToNanos().toString(), w[1].attributes["emb.thread_blockage.last_known_time_unix_nano"])
        }
    }

    // FINDING: ThreadBlockageSampler emits duplicate intervals for one blockage when read races Unblocked
    @Test
    fun `finding - concurrent Unblocked and getThreadBlockageIntervals emits duplicate intervals`() {
        val clock = FakeClock(1000L)
        val sampler = ThreadBlockageSampler(
            clock = clock,
            targetThread = Thread.currentThread(),
            maxIntervalsPerSession = 2,
            maxSamplesPerInterval = 80,
            stacktraceFrameLimit = 100,
        )
        // Seed completed intervals so clearLeastValuableSamples widens the window between intervals.add and currentBlockage.set(null)
        repeat(50) {
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            clock.tick(100)
            sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
        }

        var sawDuplicate = false
        val readerStop = AtomicReference(false)
        val duplicateObserved = CountDownLatch(1)
        val reader = Thread {
            while (!readerStop.get()) {
                val list = sampler.getThreadBlockageIntervals()
                val startTimes = list.map { it.startTime }
                if (startTimes.size != startTimes.distinct().size) {
                    sawDuplicate = true
                    duplicateObserved.countDown()
                    break
                }
            }
        }
        reader.start()
        try {
            repeat(40) {
                if (sawDuplicate) return@repeat
                sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
                sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
                clock.tick(10)
                sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
            }
        } finally {
            readerStop.set(true)
            reader.join(2000)
        }
        // Contract: no single blockage should appear twice (once completed and once in-progress)
        assertTrue("Expected no duplicate startTime intervals, but saw duplicate in concurrent read", !sawDuplicate)
    }

    // FINDING (C13 Edge Case 10): onIntervalCompleted racing onPostSessionChange repopulates cleared spanCache
    @Test
    fun `finding - onIntervalCompleted racing onPostSessionChange repopulates spanCache with stale session spans`() {
        val clock = FakeClock(1000L)
        val enterMap = CountDownLatch(1)
        val releaseMap = CountDownLatch(1)
        val mapCalls = AtomicInteger()

        val cache = ThreadBlockageSpanCache(clock, Random(1)) { interval, traceId, spanId ->
            if (mapCalls.incrementAndGet() == 1) {
                enterMap.countDown()
                releaseMap.await(2, TimeUnit.SECONDS)
            }
            mapIntervalToSpan(interval, clock, traceId, spanId)
        }

        val sampler = ThreadBlockageSampler(
            clock = clock,
            targetThread = Thread.currentThread(),
            maxIntervalsPerSession = 5,
            maxSamplesPerInterval = 80,
            stacktraceFrameLimit = 100,
        )
        val service = ThreadBlockageServiceImpl(
            args = FakeInstrumentationArgs(mockk(), clock = clock),
            blockedThreadDetector = rule.blockedThreadDetector,
            watchdogWorker = rule.worker,
            stacktraceSampler = sampler,
            spanCache = cache,
        )

        // Session 1 completes an interval with startTime = 1000L
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, 1000L)
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, 1000L)
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, 2000L)

        // Watchdog thread starts onIntervalCompleted() and blocks inside mapper after reading Session 1 intervals
        val watchdog = Thread { service.onIntervalCompleted() }
        watchdog.start()
        assertTrue(enterMap.await(2, TimeUnit.SECONDS))

        // Session thread runs onPostSessionChange() (blocks on cache.clear() until watchdog releases lock, OR runs between
        // getThreadBlockageIntervals() and cache.map(); here we simulate the latter by letting clear() run first)
        releaseMap.countDown()
        watchdog.join(2000)

        // Now demonstrate the exact window: read Session 1 intervals, clear on session change, then map stale intervals
        val session1Intervals = sampler.getThreadBlockageIntervals()
        val session1SpanId = cache.map(session1Intervals).single().spanId
        service.onPostSessionChange()
        // Stale onIntervalCompleted finishes its map() call after onPostSessionChange() cleared cache
        cache.map(session1Intervals)

        // If Session 2 ever produces an interval with the same startTime (e.g. clock jump or in-progress),
        // the stale cache entry leaks Session 1's spanId into Session 2!
        val session2Interval = ThreadBlockageInterval(startTime = 1000L, endTime = 2500L)
        val session2SpanId = cache.map(listOf(session2Interval)).single().spanId
        assertNotEquals("Stale cache entry from Session 1 leaked spanId into Session 2", session1SpanId, session2SpanId)
    }

    // FINDING (C13 Edge Case 17): background then foreground while blocked strands currentBlockage forever
    @Test
    fun `finding - background and foreground during a blockage strands the in-progress interval across sessions`() {
        with(rule) {
            clock.setCurrentTime(1000L)
            service.startCapture()

            // Trigger a blockage on the detector
            clock.setCurrentTime(3000L)
            blockedThreadDetector.onMonitorThreadInterval(3000L)
            assertEquals(1, service.snapshotSpans().size)

            // App goes to background, then returns to foreground before the old heartbeat completes
            service.onBackground()
            clock.setCurrentTime(4000L)
            service.onForeground()

            // Target thread now responds normally
            clock.setCurrentTime(4100L)
            blockedThreadDetector.onTargetThreadProcessedMessage(4100L)

            // Session ends and a new session starts
            service.onPostSessionChange()

            // Contract: once the thread recovered and the session changed, no stale in-progress blockage should remain
            assertEquals(
                "In-progress blockage was stranded across background/foreground and session change",
                0,
                service.snapshotSpans().size,
            )
        }
    }
}
