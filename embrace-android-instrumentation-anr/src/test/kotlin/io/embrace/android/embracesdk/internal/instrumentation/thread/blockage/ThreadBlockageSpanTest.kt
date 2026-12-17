package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.stacktrace.ThreadSample
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.JvmAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val START_TIME_MS = 10_000L
private const val DETECTED_TIME_MS = 11_000L

internal class ThreadBlockageSpanTest {

    private lateinit var token: FakeSpanToken
    private lateinit var blockage: ThreadBlockage
    private lateinit var checkedDurations: MutableList<Long>

    @Before
    fun setUp() {
        checkedDurations = mutableListOf()
        blockage = ThreadBlockage(
            startTimeMs = START_TIME_MS,
            stacktraceSampler = ThreadStacktraceSampler(FakeClock(), Thread.currentThread(), 80, 200),
        )
    }

    @Test
    fun `samples are recorded as they are taken if the blockage qualifies immediately`() {
        val span = createSpan(minDurationMs = 1000)
        assertIntervalCode("0")

        span.addSample(11_100, "a")
        assertEventTimes(11_100)
        span.addSample(11_200, "b")
        assertEventTimes(11_100, 11_200)

        span.end(11_300)
        assertEventTimes(11_100, 11_200)
        assertIntervalCode("0")
        assertEquals(11_300L, token.endTimeMs)
        assertNull(token.errorCode)
    }

    @Test
    fun `withheld samples are recorded in order once the blockage qualifies partway`() {
        val span = createSpan(minDurationMs = 1300)
        span.addSample(11_100, "a")
        span.addSample(11_200, "b")
        assertEventTimes()
        assertIntervalCode("1")

        span.addSample(11_300, "c")
        assertEventTimes(11_100, 11_200, 11_300)
        assertIntervalCode("0")

        span.addSample(11_400, "d")
        span.end(11_500)
        assertEventTimes(11_100, 11_200, 11_300, 11_400)
        assertEquals(listOf("a", "b", "c", "d"), stacktraces())
        assertIntervalCode("0")
    }

    @Test
    fun `withheld samples are recorded if the blockage only qualifies when it stops`() {
        val span = createSpan(minDurationMs = 1500)
        span.addSample(11_100, "a")
        span.addSample(11_200, "b")
        assertEventTimes()

        span.end(11_500)
        assertEventTimes(11_100, 11_200)
        assertIntervalCode("0")
        assertEquals(listOf(1000L, 1100L, 1200L, 1500L), checkedDurations)
    }

    @Test
    fun `blockage that never qualifies has no samples`() {
        val span = createSpan(minDurationMs = 5000)
        span.addSample(11_100, "a")
        span.end(11_200)

        assertEventTimes()
        assertIntervalCode("1")
        assertEquals(11_200L, token.endTimeMs)
    }

    @Test
    fun `blockage stays qualified if it ends before its last sample was taken`() {
        val span = createSpan(minDurationMs = 1100)
        span.addSample(11_100, "a")
        span.end(11_050)

        assertEventTimes(11_100)
        assertIntervalCode("0")
    }

    @Test
    fun `last known time advances while samples are withheld and ends as the end time`() {
        val span = createSpan(minDurationMs = 5000)
        assertEquals(DETECTED_TIME_MS, token.lastKnownTimeMs())

        span.addSample(11_100, "a")
        assertEquals(11_100L, token.lastKnownTimeMs())
        span.addSample(11_200, "b")
        assertEquals(11_200L, token.lastKnownTimeMs())
        span.onStillBlocked(11_250)
        assertEquals(11_250L, token.lastKnownTimeMs())
        assertEventTimes()

        span.end(11_300)
        assertEquals(11_300L, token.lastKnownTimeMs())
        assertEquals(11_300L, token.endTimeMs)
    }

    @Test
    fun `sample attributes are recorded and repeated stacktraces are omitted`() {
        val span = createSpan(minDurationMs = 1000)
        span.addSample(11_100, "a", "b", frameCount = 10_000)
        span.addSample(11_200, "a", "b", frameCount = 10_000)
        span.addSample(11_300, "a", "b", frameCount = 10_000)
        span.addSample(11_400, "c")
        span.addSample(11_500, "a", "b")
        blockage.addSample(ThreadSampleMetadata(sample = null, sampleTimeMs = 11_600, sampleOverheadMs = 0))
        span.onStillBlocked(11_600)

        assertEquals(listOf("a\nb", null, null, "c", "a\nb", null), stacktraces())
        assertTrue(token.events.all { it.name == "perf.thread_blockage_sample" })
        assertEquals(
            mapOf(
                "emb.type" to "perf.thread_blockage_sample",
                EmbAnrAttributes.SAMPLE_OVERHEAD to 2L.millisToNanos().toString(),
                EmbAnrAttributes.SAMPLE_CODE to "0",
                JvmAttributes.JVM_THREAD_STATE to "BLOCKED",
                EmbAnrAttributes.THREAD_PRIORITY to "5",
                EmbAnrAttributes.FRAME_COUNT to "10000",
                ExceptionAttributes.EXCEPTION_STACKTRACE to "a\nb",
            ),
            token.events.first().attributes,
        )
        assertEquals(
            listOf("0", "0", "0", "0", "0", "1"),
            token.events.map { it.attributes[EmbAnrAttributes.SAMPLE_CODE] },
        )
    }

    private fun createSpan(minDurationMs: Long): ThreadBlockageSpan {
        token = FakeTelemetryDestination().startSpanCapture(
            name = "thread-blockage",
            startTimeMs = START_TIME_MS,
            type = EmbType.Performance.ThreadBlockage,
        ) as FakeSpanToken
        return ThreadBlockageSpan(
            token = token,
            blockage = blockage,
            currentTimeMs = DETECTED_TIME_MS,
            keepsSamples = { durationMs ->
                checkedDurations.add(durationMs)
                durationMs >= minDurationMs
            },
        )
    }

    private fun ThreadBlockageSpan.addSample(timeMs: Long, vararg frames: String, frameCount: Int = frames.size) {
        blockage.addSample(
            ThreadSampleMetadata(
                sample = ThreadSample(
                    threadId = 1,
                    state = Thread.State.BLOCKED,
                    name = "main",
                    priority = 5,
                    lines = frames.toList(),
                    frameCount = frameCount,
                ),
                sampleTimeMs = timeMs,
                sampleOverheadMs = 2,
            ),
        )
        onStillBlocked(timeMs)
    }

    private fun ThreadBlockageSpan.end(endTimeMs: Long) = finish(endTimeMs).invoke()

    private fun assertEventTimes(vararg timesMs: Long) {
        assertEquals(timesMs.toList(), token.sampleTimesMs())
    }

    private fun assertIntervalCode(code: String) {
        assertEquals(code, token.intervalCode())
    }

    private fun stacktraces(): List<Any?> = token.events.map { it.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE] }
}
