@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChange
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalClose
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.security.MessageDigest

private const val NO_PARENT_SPAN_ID = "0000000000000000"
private const val ID_SEED_PREFIX = "states:"
private const val TRACE_ID_BYTES = 16
private const val SPAN_ID_BYTES = 8
private const val NANOS_IN_MILLI = 1_000_000L
private const val TRUE = "true"

private val COPIED_IDS = listOf(
    EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
    EmbSessionAttributes.EMB_SESSION_PART_ID,
    EmbSessionAttributes.EMB_USER_SESSION_ID,
)

/**
 * Builds the span that delivers a session part's state changes, or null when [sessionPartSpan] does not carry a part id to
 * derive the span's identity from.
 *
 * The result is a pure function of the journal and [sessionPartSpan], ids included, which makes a repeated read of the same
 * part harmless.
 */
fun StateJournalContents.toChangeLogSpan(sessionPartSpan: Span): Span? {
    val partAttributes = sessionPartSpan.attributes.orEmpty()
    val partId = partAttributes.firstOrNull { it.key == EmbSessionAttributes.EMB_SESSION_PART_ID }?.data
    if (partId.isNullOrEmpty()) {
        return null
    }
    val digest = MessageDigest.getInstance("SHA-256").digest((ID_SEED_PREFIX + partId).toByteArray(Charsets.UTF_8))

    val attributes = ArrayList<Attribute>()
    attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
    attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
    for (key in COPIED_IDS) {
        partAttributes.firstOrNull { it.key == key }?.let(attributes::add)
    }
    attributes.add(Attribute(StateKeys.INITIAL_SEQUENCE, open.sequence.toString()))
    for (value in open.values) {
        attributes.add(Attribute(StateKeys.INITIAL_VALUE_PREFIX + value.name, value.text))
        if (value.generated) {
            attributes.add(Attribute(StateKeys.INITIAL_VALUE_TYPE_PREFIX + value.name, StateKeys.SYSTEM_VALUE_TYPE))
        }
    }
    for (count in open.not_in_session) {
        if (count.count > 0) {
            attributes.add(Attribute(StateKeys.NOT_IN_SESSION_COUNT_PREFIX + count.name, count.count.toString()))
        }
    }
    if (close != null) {
        attributes.addClosingAttributes(close)
    } else {
        attributes.add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
        attributes.add(Attribute(StateKeys.TRUNCATED, TRUE))
        for (limit in limits) {
            val name = limit.name
            val key = if (name == null) StateKeys.GLOBAL_CHANGE_LIMIT else StateKeys.CHANGE_LIMIT_PREFIX + name
            attributes.add(Attribute(key, limit.limit.toString()))
        }
    }

    return Span(
        traceId = digest.toHex(0, TRACE_ID_BYTES),
        spanId = digest.toHex(TRACE_ID_BYTES, SPAN_ID_BYTES),
        parentSpanId = NO_PARENT_SPAN_ID,
        name = StateKeys.CHANGE_LOG_SPAN_NAME,
        startTimeNanos = sessionPartSpan.startTimeNanos,
        endTimeNanos = sessionPartSpan.endTimeNanos,
        status = if (close == null) Span.Status.ERROR else Span.Status.UNSET,
        events = changes.map(StateJournalChange::toEvent),
        attributes = attributes,
        links = null,
    )
}

private fun MutableList<Attribute>.addClosingAttributes(close: StateJournalClose) {
    if (close.refused_changes > 0) {
        add(Attribute(StateKeys.DROPPED_CHANGES, close.refused_changes.toString()))
    }
    close.global_limit?.let { add(Attribute(StateKeys.GLOBAL_CHANGE_LIMIT, it.toString())) }
    for (state in close.states) {
        val unlisted = state.refused_changes.toLong() + state.reported_drops.toLong()
        if (unlisted > 0) {
            add(Attribute(StateKeys.DROPPED_COUNT_PREFIX + state.name, unlisted.coerceAtMost(Int.MAX_VALUE.toLong()).toString()))
        }
        state.limit?.let { add(Attribute(StateKeys.CHANGE_LIMIT_PREFIX + state.name, it.toString())) }
        val finalText = state.final_text
        if (state.refused_changes > 0 && finalText != null) {
            add(Attribute(StateKeys.FINAL_VALUE_PREFIX + state.name, finalText))
            if (state.final_generated) {
                add(Attribute(StateKeys.FINAL_VALUE_TYPE_PREFIX + state.name, StateKeys.SYSTEM_VALUE_TYPE))
            }
            state.final_sequence?.let { add(Attribute(StateKeys.FINAL_SEQUENCE_PREFIX + state.name, it.toString())) }
        }
    }
}

private fun StateJournalChange.toEvent(): SpanEvent {
    val attributes = ArrayList<Attribute>(2 + attributes.size)
    attributes.add(Attribute(StateKeys.SEQUENCE, sequence.toString()))
    attributes.add(Attribute(StateKeys.NEW_VALUE, text))
    if (generated) {
        attributes.add(Attribute(StateKeys.NEW_VALUE_TYPE, StateKeys.SYSTEM_VALUE_TYPE))
    }
    for (attribute in this.attributes) {
        attributes.add(Attribute(attribute.key, attribute.text))
    }
    return SpanEvent(
        name = StateKeys.CHANGE_EVENT_NAME_PREFIX + name,
        timestampNanos = timestamp_ms * NANOS_IN_MILLI,
        attributes = attributes,
    )
}

private const val HEX_DIGITS = "0123456789abcdef"

private fun ByteArray.toHex(offset: Int, count: Int): String {
    val builder = StringBuilder(count * 2)
    for (index in offset until offset + count) {
        val byte = this[index].toInt() and 0xff
        builder.append(HEX_DIGITS[byte ushr 4]).append(HEX_DIGITS[byte and 0x0f])
    }
    return builder.toString()
}
