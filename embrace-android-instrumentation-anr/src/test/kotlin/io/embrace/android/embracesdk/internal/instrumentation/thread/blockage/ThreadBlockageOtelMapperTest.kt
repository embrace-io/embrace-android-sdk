package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.arch.stacktrace.ThreadSample
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.JvmAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

private const val END_TIME_MS = 2000L
private const val START_TIME_MS = 1000L
private const val LAST_KNOWN_TIME = 3000L
private const val FIRST_SAMPLE_MS: Long = 15000000L
private const val SECOND_SAMPLE_MS: Long = 15000100L
private const val FIRST_SAMPLE_OVERHEAD_MS = 3L
private const val SECOND_SAMPLE_OVERHEAD_MS = 5L

internal class ThreadBlockageOtelMapperTest {

    private val threadSample = ThreadSample(
        threadId = 1,
        state = Thread.State.BLOCKED,
        name = "main",
        priority = 5,
        lines = listOf(
            "com.example.app.MainActivity.onCreate(MainActivity.kt:10)",
            "com.example.app.MainActivity.onCreate(MainActivity.kt:20)",
        ),
        frameCount = 2,
    )
    private val truncatedThreadSample = ThreadSample(
        threadId = 1,
        state = Thread.State.BLOCKED,
        name = "main",
        priority = 5,
        lines = listOf(
            "com.example.app.MainActivity.onCreate(MainActivity.kt:10)",
            "com.example.app.MainActivity.onCreate(MainActivity.kt:20)",
        ),
        frameCount = 10000,
    )

    private val firstSample = ThreadBlockageSample(
        timestamp = FIRST_SAMPLE_MS,
        sampleOverheadMs = FIRST_SAMPLE_OVERHEAD_MS,
        threadSample = threadSample,
        stacktrace = threadSample.lines?.joinToString("\n"),
    )

    private val secondSample = ThreadBlockageSample(
        timestamp = SECOND_SAMPLE_MS,
        sampleOverheadMs = SECOND_SAMPLE_OVERHEAD_MS,
        threadSample = threadSample,
        stacktrace = threadSample.lines?.joinToString("\n"),
    )

    private val truncatedSecondSample = ThreadBlockageSample(
        timestamp = SECOND_SAMPLE_MS,
        sampleOverheadMs = SECOND_SAMPLE_OVERHEAD_MS,
        threadSample = truncatedThreadSample,
        stacktrace = truncatedThreadSample.lines?.joinToString("\n"),
    )

    private val completedInterval = ThreadBlockageInterval(
        startTime = START_TIME_MS,
        endTime = END_TIME_MS,
        samples = listOf(firstSample, secondSample),
    )

    private val completedIntervalWithTruncatedSample = ThreadBlockageInterval(
        startTime = START_TIME_MS,
        endTime = END_TIME_MS,
        samples = listOf(firstSample, truncatedSecondSample),
    )

    private val inProgressInterval =
        completedInterval.copy(endTime = null, lastKnownTime = LAST_KNOWN_TIME)

    private val clearedInterval = completedInterval.copy(samples = null, code = ThreadBlockageInterval.CODE_SAMPLES_CLEARED)

    private lateinit var clock: FakeClock
    private val random = Random(0)

    private val intervalWithLimitedSample = completedInterval.copy(
        samples = List(100) { k ->
            if (k >= 80) {
                firstSample.copy(code = ThreadBlockageSample.CODE_SAMPLE_LIMIT_REACHED)
            } else {
                firstSample
            }
        },
    )

    @Before
    fun setUp() {
        clock = FakeClock()
    }

    @Test
    fun `map completed interval`() {
        val span = mapInterval(completedInterval)
        span.assertCommonOtelCharacteristics()
        assertEquals(END_TIME_MS, span.endTimeNanos?.nanosToMillis())
        assertEquals("0", span.attributes?.findAttribute(EmbAnrAttributes.INTERVAL_CODE)?.data)

        // validate samples
        val events = checkNotNull(span.events)
        assertEquals(2, events.size)
        assertSampleMapped(events[0], firstSample)
        assertSampleMapped(events[1], secondSample)
    }

    @Test
    fun `map in progress interval`() {
        val span = mapInterval(inProgressInterval)
        span.assertCommonOtelCharacteristics()

        assertEquals(clock.now().millisToNanos(), span.endTimeNanos)
        val attributes = checkNotNull(span.attributes)
        val lastKnownTime =
            checkNotNull(attributes.findAttribute(EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO).data)
        assertEquals(LAST_KNOWN_TIME, lastKnownTime.toLong().nanosToMillis())

        // validate samples
        val events = checkNotNull(span.events)
        assertEquals(2, events.size)
        assertSampleMapped(events[0], firstSample)
        assertSampleMapped(events[1], secondSample)
    }

    @Test
    fun `map cleared interval`() {
        val span = mapInterval(clearedInterval)
        span.assertCommonOtelCharacteristics()
        assertEquals("1", span.attributes?.findAttribute(EmbAnrAttributes.INTERVAL_CODE)?.data)
        assertEquals(0, span.events?.size)
    }

    @Test
    fun `map limited sample`() {
        val span = mapInterval(intervalWithLimitedSample)
        span.assertCommonOtelCharacteristics()
        assertEquals("0", span.attributes?.findAttribute(EmbAnrAttributes.INTERVAL_CODE)?.data)

        // validate samples
        val events = checkNotNull(span.events)
        assertEquals(100, events.size)
        events.forEachIndexed { index, event ->
            if (index >= 80) {
                assertSampleMapped(event, firstSample.copy(code = ThreadBlockageSample.CODE_SAMPLE_LIMIT_REACHED))
            } else {
                assertSampleMapped(event, firstSample)
            }
        }
    }

    @Test
    fun `truncated stack shows the pre-truncated frame count`() {
        val span = mapInterval(completedIntervalWithTruncatedSample)
        val events = checkNotNull(span.events)
        assertEquals(2, events.size)
        assertSampleMapped(events[1], truncatedSecondSample)
    }

    @Test
    fun `a snapshot cuts each sample's stack trace by line or goes without it, and a recorded span keeps it whole`() {
        val lines = (0 until 500).map { "com.example.app.SomeClass.someMethod(SomeClass.kt:$it)".padEnd(100, 'x') }
        val sample = firstSample.copy(stacktrace = lines.joinToString("\n"))
        val span = mapInterval(completedInterval.copy(samples = listOf(sample, secondSample)))

        val events = checkNotNull(span.withStacktracesCapped(32768).events)
        assertEquals(lines.take(324).joinToString("\n"), events[0].stacktrace())
        assertSampleMapped(events[1], secondSample)
        assertEquals(sample.stacktrace, checkNotNull(span.events).first().stacktrace())
        val short = mapInterval(completedInterval)
        assertSame(short, short.withStacktracesCapped(32768))
        val without = checkNotNull(span.withoutStacktraces().events)
        assertEquals(2, without.size)
        without.forEach { event ->
            assertTrue(event.attributes.orEmpty().none { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE })
        }
    }

    private fun mapInterval(interval: ThreadBlockageInterval): Span =
        mapIntervalToSpan(interval, clock, generateId(16, random), generateId(8, random))

    private fun Span.assertCommonOtelCharacteristics() {
        assertNotNull(traceId)
        assertNotNull(spanId)
        assertEquals("0000000000000000", parentSpanId)
        assertEquals("emb-thread-blockage", name)
        assertEquals(START_TIME_MS, startTimeNanos?.nanosToMillis())
        assertNotEquals(Span.Status.Error, status)
        assertEquals("perf.thread_blockage", attributes?.findAttribute("emb.type")?.data)
    }

    @Test
    fun `generateId matches format-based hex encoding`() {
        listOf(0, 1, 42, 12345).forEach { seed ->
            listOf(16, 8).forEach { numBytes ->
                val id = generateId(numBytes, Random(seed))
                val expectedBytes = ByteArray(numBytes).also { Random(seed).nextBytes(it) }
                val expected = expectedBytes.joinToString("") { "%02x".format(it) }
                assertEquals(numBytes * 2, id.length)
                assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' })
                assertEquals(expected, id)
            }
        }
    }

    private fun assertSampleMapped(event: SpanEvent, sample: ThreadBlockageSample) {
        assertEquals("perf.thread_blockage_sample", event.name)
        assertEquals("perf.thread_blockage_sample", event.attributes?.findAttribute("emb.type")?.data)
        assertEquals(sample.timestamp, checkNotNull(event.timestampNanos).nanosToMillis())

        val attrs = checkNotNull(event.attributes)
        val overhead = attrs.findAttribute(EmbAnrAttributes.SAMPLE_OVERHEAD).data
        assertEquals(sample.sampleOverheadMs, overhead?.toLong()?.nanosToMillis())

        assertEquals(sample.code, attrs.findAttribute(EmbAnrAttributes.SAMPLE_CODE).data?.toInt())

        // validate threads
        val thread = checkNotNull(sample.threadSample)
        assertEquals(thread.state.toString(), attrs.findAttribute(JvmAttributes.JVM_THREAD_STATE).data)
        assertEquals(thread.priority, attrs.findAttribute(EmbAnrAttributes.THREAD_PRIORITY).data?.toInt())
        assertEquals(thread.frameCount, attrs.findAttribute(EmbAnrAttributes.FRAME_COUNT).data?.toInt())
        assertSame(
            checkNotNull(sample.stacktrace),
            attrs.findAttribute(ExceptionAttributes.EXCEPTION_STACKTRACE).data,
        )
    }

    private fun SpanEvent.stacktrace(): String? = attributes?.findAttribute(ExceptionAttributes.EXCEPTION_STACKTRACE)?.data

    private fun List<Attribute>.findAttribute(key: String): Attribute {
        return single { it.key == key }
    }
}
