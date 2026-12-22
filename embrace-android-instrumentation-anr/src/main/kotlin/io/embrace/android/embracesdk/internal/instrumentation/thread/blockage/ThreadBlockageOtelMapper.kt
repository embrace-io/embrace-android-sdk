package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.utils.PropertyUtils
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.JvmAttributes
import kotlin.random.Random

private const val INVALID_SPAN_ID: String = "0000000000000000"
private val HEX_DIGITS = "0123456789abcdef".toCharArray()

internal fun mapIntervalToSpan(
    interval: ThreadBlockageInterval,
    clock: Clock,
    traceId: String,
    spanId: String,
): Span {
    val attrs = mapIntervalToSpanAttributes(interval)
    val events = mapIntervalToSpanEvents(interval)
    return Span(
        traceId = traceId,
        spanId = spanId,
        parentSpanId = INVALID_SPAN_ID,
        name = "emb-thread-blockage",
        startTimeNanos = interval.startTime.millisToNanos(),
        endTimeNanos = (interval.endTime ?: clock.now()).millisToNanos(),
        status = Span.Status.Unset,
        attributes = attrs,
        events = events,
    )
}

internal fun mapIntervalToSpanAttributes(interval: ThreadBlockageInterval): List<Attribute> {
    val attrs = mutableListOf<Attribute>()
    attrs.add(Attribute("emb.type", "perf.thread_blockage"))

    interval.code?.let {
        attrs.add(Attribute(EmbAnrAttributes.INTERVAL_CODE, it.toString()))
    }
    interval.lastKnownTime?.let {
        attrs.add(Attribute(EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO, it.millisToNanos().toString()))
    }
    return attrs
}

private fun mapIntervalToSpanEvents(interval: ThreadBlockageInterval): List<SpanEvent> {
    return interval.samples?.map(::mapSampleToSpanEvent) ?: emptyList()
}

internal fun mapSampleToSpanEvent(sample: ThreadBlockageSample): SpanEvent {
    val attrs = mutableListOf<Attribute>()
    attrs.add(Attribute("emb.type", "perf.thread_blockage_sample"))

    sample.sampleOverheadMs?.let {
        attrs.add(Attribute(EmbAnrAttributes.SAMPLE_OVERHEAD, it.millisToNanos().toString()))
    }
    sample.code?.let {
        attrs.add(Attribute(EmbAnrAttributes.SAMPLE_CODE, it.toString()))
    }
    sample.threadSample?.let { threadTrace ->
        attrs.add(Attribute(JvmAttributes.JVM_THREAD_STATE, threadTrace.state.toString()))
        attrs.add(Attribute(EmbAnrAttributes.THREAD_PRIORITY, threadTrace.priority.toString()))
        attrs.add(Attribute(EmbAnrAttributes.FRAME_COUNT, threadTrace.frameCount.toString()))
        sample.stacktrace?.let {
            attrs.add(Attribute(ExceptionAttributes.EXCEPTION_STACKTRACE, it))
        }
    }
    return SpanEvent(
        name = "perf.thread_blockage_sample",
        timestampNanos = sample.timestamp.millisToNanos(),
        attributes = attrs,
    )
}

/**
 * This span with each sample's stack trace cut to [maxLength]. A snapshot reaches the payload without passing the
 * span limits a recorded span does, so it is cut here instead.
 */
internal fun Span.withStacktracesCapped(maxLength: Int): Span {
    val tooLong = { attribute: Attribute ->
        attribute.key == ExceptionAttributes.EXCEPTION_STACKTRACE && (attribute.data?.length ?: 0) > maxLength
    }
    if (events?.none { event -> event.attributes?.any(tooLong) == true } != false) {
        return this
    }
    return copy(
        events = events?.map { event ->
            event.copy(
                attributes = event.attributes?.map { attribute ->
                    if (tooLong(attribute)) {
                        attribute.copy(data = PropertyUtils.truncateStacktrace(checkNotNull(attribute.data), maxLength))
                    } else {
                        attribute
                    }
                },
            )
        },
    )
}

/**
 * This span with no sample's stack trace, for when [withStacktracesCapped] fails.
 */
internal fun Span.withoutStacktraces(): Span = copy(
    events = events?.map { event ->
        event.copy(attributes = event.attributes?.filter { it.key != ExceptionAttributes.EXCEPTION_STACKTRACE })
    },
)

internal fun generateId(numBytes: Int, random: Random): String {
    val bytes = ByteArray(numBytes)
    do {
        random.nextBytes(bytes)
    } while (bytes.all { it == 0.toByte() })
    val chars = CharArray(numBytes * 2)
    var index = 0
    for (b in bytes) {
        val i = b.toInt() and 0xFF
        chars[index++] = HEX_DIGITS[i shr 4]
        chars[index++] = HEX_DIGITS[i and 0x0F]
    }
    return chars.concatToString()
}

internal fun List<Attribute>.toEmbracePayload(): Map<String, String> =
    associate { Pair(it.key ?: "", it.data ?: "") }.filterKeys { it.isNotBlank() }

internal fun SpanEvent.toArchSpanEvent(): io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent =
    SpanEventImpl(
        name ?: "",
        timestampNanos ?: 0,
        attributes?.toEmbracePayload() ?: emptyMap(),
    )
