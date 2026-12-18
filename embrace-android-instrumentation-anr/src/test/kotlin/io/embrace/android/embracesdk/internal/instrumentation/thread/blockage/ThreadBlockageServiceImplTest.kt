package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.concurrency.SingleThreadTestScheduledExecutor
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.mockk.mockk
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.lang.Thread.currentThread
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.random.Random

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

    @Before
    fun setUp() {
        watchdogExecutorService.reset()
        watchdogExecutorService.submit { rule.watchdogMonitorThread.set(currentThread()) }
            .get(1L, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        watchdogExecutorService.shutdown()
        watchdogExecutorService.awaitTermination(1L, TimeUnit.SECONDS)
        assertFalse(watchdogExecutorService.executing.get())
    }

    @Test
    fun testFinishInitialization() {
        with(rule) {
            val configService = FakeConfigService()
            watchdogExecutorService.submit {
                service.startCapture()
            }.get(1L, TimeUnit.SECONDS)
            // verify the config service was changed from the bootstrapped early version
            assertNotSame(this.fakeConfigService, configService)
        }
    }

    @Test
    fun testCleanCollections() {
        with(rule) {
            // assert the interval was added
            createThreadBlockageInterval()

            // create in progress interval
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())

            val intervals = stacktraceSampler.getThreadBlockageIntervals()
            assertEquals(2, intervals.size)

            // the interval should be removed here
            service.onPostSessionChange()
            watchdogExecutorService.shutdown()
            watchdogExecutorService.awaitTermination(1, TimeUnit.SECONDS)
            assertEquals(1, stacktraceSampler.getThreadBlockageIntervals().size)
        }
    }

    @Test
    fun testGetIntervals() {
        with(rule) {
            repeat(5) {
                createThreadBlockageInterval()
            }

            val intervals = service.snapshotSpans()
            assertEquals(5, intervals.size)
        }
    }

    @Test
    fun `consecutive snapshots reuse completed spans and keep ids stable`() {
        with(rule) {
            repeat(2) {
                createThreadBlockageInterval()
            }
            createThreadBlockageInterval(complete = false)

            val first = service.snapshotSpans()
            val second = service.snapshotSpans()
            assertEquals(3, second.size)
            first.zip(second).forEach { (a, b) ->
                assertEquals(a.traceId, b.traceId)
                assertEquals(a.spanId, b.spanId)
            }
            first.take(2).zip(second.take(2)).forEach { (a, b) ->
                val aEvents = checkNotNull(a.events)
                val bEvents = checkNotNull(b.events)
                assertEquals(aEvents.size, bEvents.size)
                aEvents.zip(bEvents).forEach { (x, y) -> assertSame(x, y) }
            }

            // completing the in-progress blockage keeps its ids
            clock.tick(1000)
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
            val completed = service.snapshotSpans()[2]
            assertEquals(first[2].traceId, completed.traceId)
            assertEquals(first[2].spanId, completed.spanId)
            assertEquals(clock.now(), completed.endTimeNanos?.nanosToMillis())
        }
    }

    @Test
    fun `snapshot drops events once an interval's samples are cleared`() {
        with(rule) {
            createThreadBlockageInterval(duration = 500)
            repeat(config.maxIntervalsPerSession - 1) {
                createThreadBlockageInterval()
            }
            val before = service.snapshotSpans().first()
            assertTrue(checkNotNull(before.events).isNotEmpty())

            createThreadBlockageInterval()
            val after = service.snapshotSpans().first()
            assertEquals(before.spanId, after.spanId)
            assertEquals(0, after.events?.size)
            assertEquals(
                ThreadBlockageInterval.CODE_SAMPLES_CLEARED.toString(),
                after.attributes?.find { it.key == EmbAnrAttributes.INTERVAL_CODE }?.data,
            )
        }
    }

    @Test
    fun `spans get new ids after a session change`() {
        with(rule) {
            createThreadBlockageInterval(complete = false)
            val first = service.snapshotSpans().single()
            service.onPostSessionChange()
            val second = service.snapshotSpans().single()
            assertNotEquals(first.spanId, second.spanId)
        }
    }

    @Test
    fun `completed intervals are mapped when they complete`() {
        with(rule) {
            createThreadBlockageInterval()
            assertEquals(1, mapCount.get())
            createThreadBlockageInterval()
            assertEquals(2, mapCount.get())

            createThreadBlockageInterval(complete = false)
            assertEquals(2, mapCount.get())
        }
    }

    @Test
    fun `snapshots cut each sample's stack trace at 32768 characters, and leave it whole without an app ID`() {
        with(rule) {
            val long = (0 until 500).joinToString("\n") {
                "com.example.app.SomeClass.someMethod(SomeClass.kt:$it)".padEnd(100, 'x')
            }
            spanTransform = { span ->
                span.copy(
                    events = span.events?.map { event ->
                        event.copy(
                            attributes = event.attributes?.map {
                                if (it.key == ExceptionAttributes.EXCEPTION_STACKTRACE) it.copy(data = long) else it
                            },
                        )
                    },
                )
            }
            createThreadBlockageInterval()
            val stacktraces = {
                service.snapshotSpans().single().events.orEmpty().map { event ->
                    checkNotNull(event.attributes?.single { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE }?.data)
                }
            }

            val capped = stacktraces()
            assertTrue(capped.isNotEmpty())
            assertTrue(capped.all { it.length <= 32768 && long.startsWith(it) })

            fakeConfigService.onlyUsingOtelExporters = true
            assertTrue(stacktraces().all { it == long })
        }
    }

    @Test
    fun `completed intervals keep one copy of each stacktrace`() {
        with(rule) {
            createThreadBlockageInterval()
            val samples = checkNotNull(stacktraceSampler.getThreadBlockageIntervals().single().samples)
            val events = checkNotNull(service.snapshotSpans().single().events)
            assertTrue(samples.isNotEmpty())
            assertEquals(samples.size, events.size)
            samples.zip(events).forEach { (sample, event) ->
                assertNull(sample.threadSample?.lines)
                assertSame(
                    checkNotNull(sample.stacktrace),
                    event.attributes?.single { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE }?.data,
                )
            }
        }
    }

    @Test
    fun `record only maps the in-progress interval once completed intervals are warmed`() {
        with(rule) {
            repeat(2) {
                createThreadBlockageInterval()
            }
            createThreadBlockageInterval(complete = false)
            val before = mapCount.get()

            service.record()
            assertEquals(before + 1, mapCount.get())
            assertEquals(3, args.destination.createdSpans.size)
        }
    }

    @Test
    fun `warmed spans and records match unwarmed ones`() {
        with(rule) {
            lateinit var warmed: ThreadBlockageServiceImpl
            val sampler = ThreadBlockageSampler(
                clock = clock,
                targetThread = currentThread(),
                maxIntervalsPerSession = config.maxIntervalsPerSession,
                maxSamplesPerInterval = config.maxStacktracesPerInterval,
                stacktraceFrameLimit = config.stacktraceFrameLimit,
                onIntervalCompleted = { warmed.onIntervalCompleted() },
            )
            val warmedArgs = FakeInstrumentationArgs(mockk(), clock = clock)
            val coldArgs = FakeInstrumentationArgs(mockk(), clock = clock)
            warmed = ThreadBlockageServiceImpl(warmedArgs, blockedThreadDetector, worker, sampler, Random(SEED))
            val cold = ThreadBlockageServiceImpl(coldArgs, blockedThreadDetector, worker, sampler, Random(SEED))

            // the first interval loses its samples once the per-session limit is exceeded
            repeat(config.maxIntervalsPerSession + 1) {
                sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
                sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
                clock.tick(1000L + it)
                sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())
            }
            assertEquals(cold.snapshotSpans(), warmed.snapshotSpans())

            warmed.record()
            cold.record()
            val warmedSpans = warmedArgs.destination.createdSpans
            val coldSpans = coldArgs.destination.createdSpans
            assertEquals(config.maxIntervalsPerSession + 1, warmedSpans.size)
            warmedSpans.zip(coldSpans).forEach { (a, b) ->
                assertEquals(b.name, a.name)
                assertEquals(b.startTimeMs, a.startTimeMs)
                assertEquals(b.endTimeMs, a.endTimeMs)
                assertEquals(b.attributes, a.attributes)
                assertEquals(b.events.map(::eventFields), a.events.map(::eventFields))
            }
        }
    }

    @Test
    fun `spans have distinct ids and at most maxIntervalsPerSession keep their events`() {
        with(rule) {
            val count = config.maxIntervalsPerSession * 3
            repeat(count) { createThreadBlockageInterval(duration = 1000L + it) }
            val spans = service.snapshotSpans()
            assertEquals(count, spans.size)
            assertEquals(count, spans.map { it.spanId }.toSet().size)
            assertEquals(config.maxIntervalsPerSession, spans.count { !it.events.isNullOrEmpty() })
            assertEquals(
                count - config.maxIntervalsPerSession,
                spans.count { span ->
                    span.attributes?.any {
                        it.key == EmbAnrAttributes.INTERVAL_CODE && it.data == ThreadBlockageInterval.CODE_SAMPLES_CLEARED.toString()
                    } == true
                },
            )
        }
    }

    @Test
    fun `an in-progress blockage is recorded with the current end time in each part`() {
        with(rule) {
            clock.setCurrentTime(1000)
            createThreadBlockageInterval(complete = false)
            service.snapshotSpans()
            clock.setCurrentTime(4000)
            service.record()
            service.onPostSessionChange()
            clock.setCurrentTime(9000)
            service.record()

            val spans = args.destination.createdSpans
            assertEquals(listOf(1000L, 1000L), spans.map { it.startTimeMs })
            assertEquals(listOf(4000L, 9000L), spans.map { it.endTimeMs })
            assertEquals(
                listOf(4000L, 9000L),
                spans.map { it.attributes[EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO]?.toLong()?.nanosToMillis() },
            )
        }
    }

    @Test
    fun `record works before startCapture, after handleCrash and after close`() {
        with(rule) {
            assertTrue(service.snapshotSpans().isEmpty())
            clock.setCurrentTime(1000)
            repeat(2) { createThreadBlockageInterval() }
            createThreadBlockageInterval(complete = false)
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
    fun `a blockage in progress over background and foreground keeps its ids and current end time`() {
        with(rule) {
            clock.setCurrentTime(1000)
            createThreadBlockageInterval(complete = false)
            val before = service.snapshotSpans().single()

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
            assertEquals(7000L, after.lastKnownTime?.nanosToMillis())
        }
    }

    @Test
    fun testGetIntervalsWhileThreadBlocked() {
        with(rule) {
            clock.setCurrentTime(500)
            createThreadBlockageInterval(complete = false)

            val intervals = service.snapshotSpans()
            val interval = intervals.single()
            assertEquals(500L, interval.startTimeNanos?.nanosToMillis())
            assertEquals(500L, interval.endTimeNanos?.nanosToMillis())
            assertEquals(500L, interval.lastKnownTime?.nanosToMillis())
        }
    }

    @Test
    fun testGetIntervalsCrashInProgress() {
        with(rule) {
            clock.setCurrentTime(500)
            createThreadBlockageInterval(complete = false)

            val intervals = service.snapshotSpans()
            assertEquals(1, intervals.size)
        }
    }

    @Test
    fun testGetIntervalsWithStacktraces() {
        with(rule) {
            clock.setCurrentTime(15020000L)

            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())
            stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
            assertEquals(1, stacktraceSampler.getThreadBlockageIntervals().size)

            // assert only one interval was added
            val intervals = service.snapshotSpans()
            val interval = intervals.single()
            assertEquals(15020000L, interval.startTimeNanos?.nanosToMillis())
            assertEquals(15020000L, interval.endTimeNanos?.nanosToMillis())
            assertEquals(15020000L, interval.lastKnownTime?.nanosToMillis())

            val tick = checkNotNull(interval.events?.single())
            assertEquals(15020000L, tick.timestampNanos?.nanosToMillis())
            assertNotNull(tick.attributes?.find { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE })
        }
    }

    @Test
    fun testIntervalStartAndEndTimes() {
        executeSynchronouslyOnCurrentThread {
            with(rule) {
                val startTs = 15020000L
                val inProgressTs = 15021500L
                val endTs = 15023000L
                clock.setCurrentTime(startTs)

                blockedThreadDetector.onMonitorThreadInterval(startTs)
                blockedThreadDetector.onTargetThreadProcessedMessage(startTs)
                blockedThreadDetector.onMonitorThreadInterval(inProgressTs)
                blockedThreadDetector.onTargetThreadProcessedMessage(endTs)

                val intervals = service.snapshotSpans()
                assertEquals(1, intervals.size)
                val interval = intervals[0]
                assertEquals(startTs, interval.startTimeNanos?.nanosToMillis())
                assertEquals(endTs, interval.endTimeNanos?.nanosToMillis())
                assertNull(interval.lastKnownTime)
            }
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
            simulateMainThreadRecovery()
            val intervals = service.snapshotSpans()
            assertEquals(0, intervals.size)
        }
    }

    private fun ThreadBlockageServiceRule<SingleThreadTestScheduledExecutor>.simulateMainThreadRecovery() {
        blockedThreadDetector.onTargetThreadProcessedMessage(clock.now())
    }

    @Test
    fun `test timestamps are updated if onMainThreadUnblocked runs before onMonitorThreadHeartbeat to prevent false positive`() {
        val startTs = 15020000L
        val endTs = 15023000L

        with(rule) {
            clock.setCurrentTime(startTs)
            service.onForeground()
            service.onBackground()
            clock.setCurrentTime(endTs)
            service.onForeground()
            simulateMainThreadRecovery()
            val intervals = service.snapshotSpans()
            assertEquals(0, intervals.size)
        }
    }

    @Test
    fun testIntervalCaptureLimit() {
        executeSynchronouslyOnCurrentThread {
            // create a service with one stacktrace
            with(rule) {
                clock.setCurrentTime(15020000L)
                val defaultLimit = 80
                val extra = 10
                val count = defaultLimit + extra

                stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())

                repeat(count) {
                    stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
                }
                stacktraceSampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())

                assertEquals(1, stacktraceSampler.getThreadBlockageIntervals().size)

                val interval = checkNotNull(stacktraceSampler.getThreadBlockageIntervals().first())
                val samples = checkNotNull(interval.samples)
                assertEquals(count, samples.size)

                // after the default limit, samples are dropped samples are still serialized
                assertEquals(
                    extra,
                    samples.count { sample ->
                        sample.threadSample == null && sample.code == ThreadBlockageSample.CODE_SAMPLE_LIMIT_REACHED
                    },
                )
                assertEquals(
                    defaultLimit,
                    samples.count { sample ->
                        sample.code == ThreadBlockageSample.CODE_DEFAULT
                    },
                )
            }
        }
    }

    @Test
    fun testReachedIntervalCaptureLimit() {
        with(rule) {
            val limit = rule.config.maxIntervalsPerSession
            repeat(limit) { count ->
                createThreadBlockageInterval()
                assertEquals(count + 1, stacktraceSampler.getThreadBlockageIntervals().size)
            }
            createThreadBlockageInterval()
            assertEquals(5, stacktraceSampler.getThreadBlockageIntervals().filter { it.samples != null }.size)
            assertEquals(1, stacktraceSampler.getThreadBlockageIntervals().filter { it.samples == null }.size)
        }
    }

    @Test
    fun testBelowThreadBlockageThreshold() {
        executeSynchronouslyOnCurrentThread {
            with(rule) {
                clock.setCurrentTime(0)
                blockedThreadDetector.onMonitorThreadInterval(700)
                blockedThreadDetector.onMonitorThreadInterval(70000)
                assertTrue(stacktraceSampler.getThreadBlockageIntervals().isEmpty())
            }
        }
    }

    @Test
    fun testAboveThreadBlockageThreshold() {
        executeSynchronouslyOnCurrentThread {
            with(rule) {
                val now = 100L
                recreateService()

                clock.setCurrentTime(now + 500)
                blockedThreadDetector.onMonitorThreadInterval(now + 500)

                clock.setCurrentTime(now + 1000)
                blockedThreadDetector.onMonitorThreadInterval(now + 1000)

                clock.setCurrentTime(now + 2001)
                blockedThreadDetector.onMonitorThreadInterval(now + 2001)

                clock.setCurrentTime(now + 10000)
                blockedThreadDetector.onMonitorThreadInterval(now + 10000)

                val samples = checkNotNull(stacktraceSampler.getThreadBlockageIntervals().single().samples)
                assertEquals(3, samples.size)
                assertEquals(now + 1000, samples[0].timestamp)
                assertEquals(now + 2001, samples[1].timestamp)
                assertEquals(now + 10000, samples[2].timestamp)
            }
        }
    }

    @Test
    fun `test handleCrash stops tracking but samples can still be retrieved`() {
        with(rule) {
            clock.setCurrentTime(14000000L)
            watchdogExecutorService.submit {
                service.onForeground()
                repeat(5) {
                    createThreadBlockageInterval()
                }
                service.handleCrash("")
            }.get(1L, TimeUnit.SECONDS)
            val intervals = service.snapshotSpans()
            assertEquals(5, intervals.size)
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

    /**
     * Some tests require running functions meant to be run in the monitoring thread synchronously on the current thread to simulate
     * conditions that are to be tested.
     */
    private fun executeSynchronouslyOnCurrentThread(action: () -> Unit) {
        with(rule) {
            synchronized(watchdogMonitorThread) {
                val previousWatchdogThread = watchdogMonitorThread.get()
                watchdogMonitorThread.set(currentThread())
                action()
                watchdogMonitorThread.set(previousWatchdogThread)
            }
        }
    }

    private fun eventFields(event: SpanEvent) = Triple(event.name, event.timestampNanos, event.attributes)

    private companion object {
        const val SEED = 42
    }

    private val Span.lastKnownTime: Long?
        get() = attributes?.find { it.key == EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO }?.data?.toLong()
}
