package io.embrace.android.embracesdk.internal.spans

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollupRule
import io.embrace.android.embracesdk.internal.instrumentation.thread.blockage.ThreadBlockageIntervalCode
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes

/**
 * Keeps samples on only the [maxIntervals] longest thread blockages. If durations are equal, the later blockage ranks higher.
 *
 * A blockage already marked as having no samples ranks below all others, so it never displaces one that has them. It can be
 * among the longest if the process died before its samples were written, as it then ends when it was last persisted.
 */
internal class ThreadBlockageRollupRule(
    private val maxIntervals: Int,
) : SpanRollupRule {

    private val samplesCleared = Attribute(
        EmbAnrAttributes.INTERVAL_CODE,
        ThreadBlockageIntervalCode.SAMPLES_CLEARED.toString(),
    )

    private val longestFirst = compareBy<Span> { samplesCleared in it.attributes.orEmpty() }
        .thenByDescending { it.durationNanos() }
        .thenByDescending { it.startTimeNanos }
        .thenByDescending { it.spanId }

    override fun appliesTo(span: Span): Boolean = span.hasEmbraceAttribute(EmbType.Performance.ThreadBlockage)

    override fun rollup(spans: List<Span>): List<Span?> {
        if (spans.size <= maxIntervals) {
            return spans
        }
        val result = spans.toMutableList()
        spans.withIndex()
            .sortedWith(compareBy(longestFirst) { it.value })
            .drop(maxIntervals)
            .forEach { result[it.index] = it.value.clearSamples() }
        return result
    }

    /**
     * An unfinished blockage is known to have lasted at least until its last sample.
     */
    private fun Span.durationNanos(): Long {
        val start = startTimeNanos ?: return 0
        val end = endTimeNanos ?: events?.mapNotNull { it.timestampNanos }?.maxOrNull() ?: return 0
        return end - start
    }

    private fun Span.clearSamples(): Span {
        val attrs = attributes.orEmpty()
        if (events.isNullOrEmpty() && samplesCleared in attrs) {
            return this
        }
        return copy(
            events = emptyList(),
            attributes = attrs.filter { it.key != EmbAnrAttributes.INTERVAL_CODE } + samplesCleared,
        )
    }
}
