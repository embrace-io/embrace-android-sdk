package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.concurrency.runActionsConcurrently
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.config.resolved.ThreadBlockageConfig
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private const val BASELINE_MS = 16000000000
private const val INTERVAL_MS = 100L
private const val MAX_INTERVALS = 5
private const val MAX_SAMPLES = 80

internal class LiveThreadBlockageSamplerTest {

    private lateinit var clock: FakeClock
    private lateinit var destination: FakeTelemetryDestination
    private lateinit var sampler: LiveThreadBlockageSampler

    private var onSpanStarted: () -> Unit = {}
    private var onSpanStopped: () -> Unit = {}
    private var onClockRead: () -> Unit = {}

    private val spans: List<FakeSpanToken>
        get() = destination.createdSpans

    @Before
    fun setup() {
        clock = FakeClock(BASELINE_MS)
        destination = FakeTelemetryDestination()
        sampler = createSampler()
    }

    @Test
    fun `a blockage is a live span until the thread responds`() {
        block()
        val span = spans.single()
        assertEquals("thread-blockage", span.name)
        assertEquals(EmbType.Performance.ThreadBlockage, span.type)
        assertEquals(BASELINE_MS, span.startTimeMs)
        assertTrue(span.isRecording())

        sample(2)
        assertEquals(listOf(BASELINE_MS + 100, BASELINE_MS + 200), span.sampleTimesMs())
        assertEquals(BASELINE_MS + 200, span.lastKnownTimeMs())
        assertTrue(span.isRecording())

        clock.tick(50)
        unblock()
        assertEquals(BASELINE_MS + 250, span.endTimeMs)
        assertEquals(1, spans.size)
    }

    @Test
    fun `a blockage shorter than the longest ones has no samples`() {
        val durationsMs = listOf(10000L, 8000L, 6000L, 4000L, 2000L, 1500L, 1200L)
        durationsMs.forEach(::recordBlockage)

        assertEquals(listOf("0", "0", "0", "0", "0", "1", "1"), spans.map { it.intervalCode() })
        assertEquals(listOf(1, 1, 1, 1, 1, 0, 0), spans.map { it.events.size })
        assertEquals(durationsMs, spans.map { checkNotNull(it.endTimeMs) - it.startTimeMs })
    }

    @Test
    fun `a blockage has samples if it is longer than the shortest of the longest ones`() {
        listOf(1000L, 2000L, 3000L, 4000L, 5000L, 6000L).forEach(::recordBlockage)
        recordBlockage(1500)
        recordBlockage(2500)
        assertEquals(listOf("1", "0"), spans.takeLast(2).map { it.intervalCode() })
        assertEquals(listOf(0, 1), spans.takeLast(2).map { it.events.size })
    }

    @Test
    fun `a blockage as long as the longest ones has samples`() {
        repeat(MAX_INTERVALS + 1) { recordBlockage(1000) }
        assertTrue(spans.all { it.intervalCode() == "0" && it.events.size == 1 })
    }

    @Test
    fun `a blockage has no samples if none are allowed`() {
        sampler = createSampler(maxIntervals = 0)
        recordBlockage(1000)
        assertEquals("1", spans.single().intervalCode())
        assertTrue(spans.single().events.isEmpty())
    }

    @Test
    fun `samples over the limit have no stacktrace`() {
        block()
        sample(100)
        unblock()

        val codes = spans.single().events.map { it.attributes[EmbAnrAttributes.SAMPLE_CODE] }
        assertEquals(List(MAX_SAMPLES) { "0" } + List(20) { "1" }, codes)
        assertEquals(List(100) { BASELINE_MS + (it + 1) * INTERVAL_MS }, spans.single().sampleTimesMs())
    }

    @Test
    fun `last known time still advances once no more samples can be taken`() {
        block()
        sample(1010)
        assertEquals(1000, spans.single().events.size)
        assertEquals(clock.now(), spans.single().lastKnownTimeMs())
    }

    @Test
    fun `stacktrace is truncated`() {
        sampler = createSampler(frameLimit = 5)
        block()
        sample(1)
        val attrs = spans.single().events.single().attributes
        assertEquals(5, attrs[ExceptionAttributes.EXCEPTION_STACKTRACE].toString().lines().size)
        assertTrue(attrs[EmbAnrAttributes.FRAME_COUNT].toString().toInt() > 5)
    }

    @Test
    fun `at most 100 blockages are recorded in a session part`() {
        repeat(110) { recordBlockage(1000) }
        assertEquals(100, spans.size)

        // not recorded in this part, but still in progress when the next one starts
        block()
        val startTimeMs = clock.now()
        sample(2)
        assertEquals(100, spans.size)
        changeSessionPart()
        sample(1)
        assertEquals(101, spans.size)
        assertEquals(startTimeMs, spans.last().startTimeMs)
        assertEquals(3, spans.last().events.size)
    }

    @Test
    fun `a blockage across a session part boundary is recorded in both parts`() {
        block()
        sample(MAX_SAMPLES - 1)
        sampler.onPreSessionEnd()
        val partEndMs = clock.now()
        sample(1)
        sampler.onPostSessionChange()
        sample(2)
        unblock()

        assertEquals(listOf(BASELINE_MS, BASELINE_MS), spans.map { it.startTimeMs })
        assertEquals(listOf(partEndMs, clock.now()), spans.map { it.endTimeMs })
        assertEquals(listOf(partEndMs, clock.now()), spans.map { it.lastKnownTimeMs() })
        assertEquals(listOf(MAX_SAMPLES - 1, MAX_SAMPLES + 2), spans.map { it.events.size })
        assertTrue(spans.all { it.errorCode == null })

        // the sample limit applies to the whole blockage
        assertEquals(2, spans.last().events.count { it.attributes[EmbAnrAttributes.SAMPLE_CODE] == "1" })
    }

    @Test
    fun `a blockage that ends between session parts is not recorded in the next one`() {
        block()
        sampler.onPreSessionEnd()
        val partEndMs = clock.now()
        clock.tick(INTERVAL_MS)
        unblock()
        sampler.onPostSessionChange()
        assertEquals(partEndMs, spans.single().endTimeMs)
    }

    @Test
    fun `a blockage that starts between session parts is recorded in the next one`() {
        sampler.onPreSessionEnd()
        block()
        sample(1)
        assertTrue(spans.isEmpty())
        sampler.onPostSessionChange()
        sample(1)
        assertEquals(2, spans.single().events.size)
        assertTrue(spans.single().isRecording())
    }

    @Test
    fun `a blockage that ends before it is sampled in a new session part is recorded in it`() {
        block()
        sample(2)
        changeSessionPart()
        clock.tick(50)
        unblock()
        assertEquals(listOf(BASELINE_MS, BASELINE_MS), spans.map { it.startTimeMs })
        assertEquals(listOf(BASELINE_MS + 200, BASELINE_MS + 250), spans.map { it.endTimeMs })
        assertEquals(listOf(2, 2), spans.map { it.events.size })
    }

    @Test
    fun `the first session part starting does not restart a blockage`() {
        block()
        sampler.onPostSessionChange()
        sample(1)
        assertTrue(spans.single().isRecording())
    }

    @Test
    fun `longest blockages are tracked separately for each session part`() {
        repeat(MAX_INTERVALS) { recordBlockage(5000) }
        recordBlockage(1000)
        changeSessionPart()
        recordBlockage(1000)
        assertEquals(listOf("1", "0"), spans.takeLast(2).map { it.intervalCode() })
    }

    @Test
    fun `a blockage that no span can be started for is retried in the next session part`() {
        block()
        sample(1)
        sampler.onPreSessionEnd()

        // as when there is no active session part
        onSpanStarted = { spans.last().discard() }
        sampler.onPostSessionChange()
        sample(3)
        assertEquals(2, spans.size)

        onSpanStarted = {}
        sampler.onPostSessionChange()
        sample(1)
        assertEquals(3, spans.size)
        assertTrue(spans.last().isRecording())
        assertEquals(BASELINE_MS, spans.last().startTimeMs)
        assertEquals(5, spans.last().events.size)
    }

    @Test
    fun `a session part can end while a span processor runs`() {
        val partEnded = mutableListOf<Boolean>()
        val endPartOnAnotherThread = {
            val ending = thread(block = ::changeSessionPart)
            ending.join(1000)
            partEnded.add(!ending.isAlive)
            Unit
        }
        onSpanStarted = endPartOnAnotherThread
        block()
        onSpanStopped = endPartOnAnotherThread
        unblock()
        assertEquals(listOf(true, true), partEnded)
        assertFalse(spans.single().isRecording())
    }

    @Test
    fun `a session part that ends while a span is starting does not start another`() {
        onSpanStarted = ::changeSessionPart
        block()
        sample(2)
        assertTrue(spans.single().isRecording())
        assertEquals(2, spans.single().events.size)
    }

    @Test
    fun `a sample being taken when a session part ends is recorded in the next one`() {
        block()
        sample(1)
        onClockRead = sampler::onPreSessionEnd
        sample(1)
        assertEquals(1, spans.single().events.size)
        assertFalse(spans.single().isRecording())

        sampler.onPostSessionChange()
        sample(1)
        assertEquals(listOf(1, 3), spans.map { it.events.size })
    }

    @Test
    fun `session parts ending on another thread while samples are taken`() {
        val finished = AtomicBoolean(false)
        val watchdog: () -> Unit = {
            try {
                repeat(200) { index ->
                    clock.tick(INTERVAL_MS)
                    block()
                    // the first blockage lasts until a part has ended during it, however the threads are scheduled
                    do {
                        sample(5)
                    } while (index == 0 && spans.size < 2)
                    unblock()
                }
            } finally {
                finished.set(true)
            }
        }
        val partChanges: () -> Unit = {
            while (!finished.get()) {
                changeSessionPart()
            }
        }
        runActionsConcurrently(listOf(watchdog, partChanges))

        assertTrue(spans.groupBy { it.startTimeMs }.any { it.value.size > 1 })
        spans.forEach { span ->
            assertFalse(span.isRecording())
            val times = span.sampleTimesMs()
            assertEquals(times.distinct().sorted(), times)
            assertTrue(times.all { it in span.startTimeMs..checkNotNull(span.endTimeMs) })
            assertEquals(span.endTimeMs, span.lastKnownTimeMs())
        }
    }

    private fun createSampler(
        maxIntervals: Int = MAX_INTERVALS,
        frameLimit: Int = ThreadBlockageConfig().stacktraceFrameLimit,
    ) = LiveThreadBlockageSampler(
        clock = {
            val action = onClockRead
            onClockRead = {}
            action()
            clock.now()
        },
        destination = object : TelemetryDestination by destination {
            override fun startSpanCapture(
                name: String,
                startTimeMs: Long,
                parent: SpanToken?,
                type: EmbType,
                private: Boolean,
            ): SpanToken {
                val token = destination.startSpanCapture(name, startTimeMs, parent, type, private)
                onSpanStarted()
                return object : SpanToken by token {
                    override fun stop(endTimeMs: Long?, errorCode: ErrorCodeAttribute?) {
                        onSpanStopped()
                        token.stop(endTimeMs, errorCode)
                    }
                }
            }
        },
        targetThread = Thread.currentThread(),
        maxIntervalsPerSession = maxIntervals,
        maxSamplesPerInterval = MAX_SAMPLES,
        stacktraceFrameLimit = frameLimit,
    )

    private fun block() = sampler.onThreadBlockageEvent(ThreadBlockageEvent.Blocked, clock.now())

    private fun unblock() = sampler.onThreadBlockageEvent(ThreadBlockageEvent.Unblocked, clock.now())

    private fun sample(count: Int) = repeat(count) {
        clock.tick(INTERVAL_MS)
        sampler.onThreadBlockageEvent(ThreadBlockageEvent.BlockedInterval, clock.now())
    }

    private fun recordBlockage(durationMs: Long) {
        block()
        sample(1)
        clock.tick(durationMs - INTERVAL_MS)
        unblock()
    }

    private fun changeSessionPart() {
        sampler.onPreSessionEnd()
        sampler.onPostSessionChange()
    }
}
