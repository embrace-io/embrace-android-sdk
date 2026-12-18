package io.embrace.android.embracesdk.internal.spans

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class ThreadBlockageRollupRuleTest {

    private lateinit var rollup: SpanRollup

    @Before
    fun setUp() {
        rollup = SpanRollup(listOf(ThreadBlockageRollupRule(MAX_INTERVALS)), FakeErrorHandler())
    }

    @Test
    fun `only the longest blockages keep samples`() {
        val durations = listOf<Long>(30, 80, 10, 50, 70, 20, 60, 40)
        val spans = durations.mapIndexed { index, duration -> blockage(index, duration) }
        val other = Span(
            spanId = "other",
            startTimeNanos = 0,
            endTimeNanos = 1,
            events = listOf(SpanEvent("event", 1)),
            attributes = listOf(Attribute("emb.type", "perf")),
        )

        val expected = spans.map { if (it.spanId in setOf("0", "2", "5")) it.cleared() else it } + other
        assertEquals(expected, rollup.rollup(spans + other))
    }

    @Test
    fun `later blockages keep samples when durations are equal`() {
        val spans = List(8) { blockage(it, 10) }
        val expected = setOf("3", "4", "5", "6", "7")
        assertEquals(expected, rollup.rollup(spans).idsWithSamples())
        assertEquals(expected, rollup.rollup(spans.reversed()).idsWithSamples())
    }

    @Test
    fun `unfinished blockages are ranked by their last sample`() {
        val completed = listOf<Long>(20, 30, 40, 50, 60).mapIndexed { index, duration -> blockage(index, duration) }
        val long = blockage(5, 45).copy(endTimeNanos = null)
        val short = blockage(6, 10).copy(endTimeNanos = null)
        val noSamples = blockage(7, 100).copy(endTimeNanos = null, events = null)

        val payload = SessionPartPayload(spans = completed, spanSnapshots = listOf(noSamples, long, short))
        val expected = SessionPartPayload(
            spans = listOf(completed[0].cleared()) + completed.drop(1),
            spanSnapshots = listOf(noSamples.cleared(), long, short.cleared()),
        )
        val result = rollup.rollup(payload, complete = true)
        assertEquals(expected, result)
        assertSame(result, rollup.rollup(result, complete = true))
    }

    @Test
    fun `blockages that are already stripped are unchanged`() {
        val stripped = List(3) { blockage(it, 10).cleared() }
        val withoutEvents = blockage(3, 10).cleared().copy(events = null)
        val full = List(5) { blockage(it + 4, 20) }
        val payload = SessionPartPayload(spans = stripped + withoutEvents + full)
        assertSame(payload, rollup.rollup(payload, complete = true))
    }

    @Test
    fun `a longer blockage that is already stripped does not displace another`() {
        val stripped = blockage(0, 100).cleared()
        val full = List(5) { blockage(it + 1, 20) }
        val payload = SessionPartPayload(spans = full + stripped)
        assertSame(payload, rollup.rollup(payload, complete = true))
    }

    @Test
    fun `payload within the limit is unchanged`() {
        val payload = SessionPartPayload(
            spans = List(4) { blockage(it, 10) },
            spanSnapshots = listOf(blockage(4, 10).copy(endTimeNanos = null)),
        )
        assertSame(payload, rollup.rollup(payload, complete = true))
    }

    @Test
    fun `rolling up any subset first gives the same result as rolling up everything once`() {
        // includes equal durations, unfinished blockages and a long one that is already stripped
        val spans = listOf<Long>(30, 80, 30, 50, 80, 20, 30, 50, 10, 60).mapIndexed { index, duration ->
            val span = blockage(index, duration)
            when {
                index % 4 == 0 -> span.copy(endTimeNanos = null)
                index == 1 -> span.cleared()
                else -> span
            }
        }
        val expected = rollup.rollup(spans)
        assertEquals(MAX_INTERVALS, expected.idsWithSamples().size)

        repeat(1 shl spans.size) { mask ->
            val (subset, remaining) = spans.partition { (mask shr spans.indexOf(it)) and 1 == 1 }
            val result = rollup.rollup(rollup.rollup(subset) + remaining)
            assertEquals(expected, result.sortedBy { it.spanId })
        }
    }

    private fun blockage(id: Int, durationNanos: Long): Span {
        val start = id * 1000L
        return Span(
            traceId = "trace",
            spanId = id.toString(),
            name = "emb-thread-blockage",
            startTimeNanos = start,
            endTimeNanos = start + durationNanos,
            status = Span.Status.Unset,
            events = listOf(
                SpanEvent("perf.thread_blockage_sample", start + 1),
                SpanEvent("perf.thread_blockage_sample", start + durationNanos),
            ),
            attributes = listOf(Attribute("emb.type", "perf.thread_blockage"), Attribute("interval_code", "0")),
        )
    }

    private fun Span.cleared(): Span = copy(
        events = emptyList(),
        attributes = listOf(Attribute("emb.type", "perf.thread_blockage"), Attribute("interval_code", "1")),
    )

    private fun List<Span>.idsWithSamples(): Set<String?> =
        filterNot { it.events.isNullOrEmpty() }.map { it.spanId }.toSet()

    private companion object {
        private const val MAX_INTERVALS = 5
    }
}
