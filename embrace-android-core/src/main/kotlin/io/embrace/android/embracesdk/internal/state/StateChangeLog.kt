package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import java.security.MessageDigest

private const val ID_SEED_PREFIX = "states:"
private const val TRACE_ID_BYTES = 16
private const val SPAN_ID_BYTES = 8
private const val HEX = "0123456789abcdef"
private const val HIGH_NIBBLE_SHIFT = 4
private const val NIBBLE_MASK = 0x0F
private const val BYTE_MASK = 0xFF

/**
 * The standard ids that the change log span copies from its session part's span, as it bypasses the tracer that would
 * normally add them.
 */
private val COPIED_IDS = listOf(
    EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
    EmbSessionAttributes.EMB_SESSION_PART_ID,
    EmbSessionAttributes.EMB_USER_SESSION_ID,
)

/**
 * Builds the span a session part's journal is delivered as: every state's value as the part opened, then one event for
 * each change the journal lists, in the journal's order, and what the journal says it does not list.
 *
 * The span has the same time range as [sessionPartSpan] and the standard session ids. Its span and trace ids are derived
 * deterministically from the session part id, and no clock or randomness is involved, so building it twice for one part
 * gives an identical span. A journal that was never closed is flagged as truncated and ended with a failure status, and
 * omits the counts and final values that only a close record provides. Returns null if [sessionPartSpan] has no session
 * part id.
 */
fun buildStateChangeLog(contents: StateJournalContents, sessionPartSpan: Span): Span? {
    val sessionAttributes = sessionPartSpan.attributes ?: return null
    val sessionPartId = sessionAttributes.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)
    if (sessionPartId.isNullOrEmpty()) {
        return null
    }
    val digest = MessageDigest.getInstance("SHA-256").digest((ID_SEED_PREFIX + sessionPartId).toByteArray(Charsets.UTF_8))
    val close = contents.close
    val cutShort = close == null

    val attributes = ArrayList<Attribute>()
    attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
    attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
    for (key in COPIED_IDS) {
        sessionAttributes.findAttributeValue(key)?.let { attributes.add(Attribute(key, it)) }
    }
    attributes.addOpening(contents.opening)
    if (close != null) {
        attributes.addClose(close)
    } else {
        attributes.addLimitsReached(contents.limits)
        attributes.add(Attribute(StateAttributes.TRUNCATED, true.toString()))
        attributes.add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
    }

    return Span(
        traceId = digest.toHex(0, TRACE_ID_BYTES),
        spanId = digest.toHex(TRACE_ID_BYTES, SPAN_ID_BYTES),
        parentSpanId = OtelIds.INVALID_SPAN_ID,
        name = StateAttributes.CHANGE_LOG_SPAN_NAME,
        startTimeNanos = sessionPartSpan.startTimeNanos,
        endTimeNanos = sessionPartSpan.endTimeNanos,
        status = if (cutShort) Span.Status.ERROR else Span.Status.UNSET,
        events = contents.changes.map(StateJournalRecord.Change::toEvent),
        attributes = attributes,
        links = emptyList(),
    )
}

private fun MutableList<Attribute>.addOpening(opening: StateJournalRecord.Opening) {
    val snapshot = opening.snapshot
    add(Attribute(StateAttributes.INITIAL_SEQ, snapshot.seq.toString()))
    for (i in 0 until snapshot.size) {
        val name = snapshot.name(i)
        val value = snapshot.value(i)
        add(Attribute(StateAttributes.INITIAL_VALUE_PREFIX + name, value.text))
        if (value.generated) {
            add(Attribute(StateAttributes.INITIAL_VALUE_TYPE_PREFIX + name, StateAttributes.VALUE_TYPE_SYSTEM))
        }
    }
    for ((name, count) in opening.notInSessionCounts) {
        if (count > 0) {
            add(Attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + name, count.toString()))
        }
    }
}

private fun MutableList<Attribute>.addClose(close: StateJournalRecord.Close) {
    if (close.refusedChanges > 0) {
        add(Attribute(StateAttributes.DROPPED_CHANGES, close.refusedChanges.toString()))
    }
    close.globalLimit?.let { add(Attribute(StateAttributes.GLOBAL_CHANGE_LIMIT, it.toString())) }
    for (state in close.states) {
        val notListed = state.refused.toLong() + state.reportedDrops.toLong()
        if (notListed > 0) {
            val count = notListed.coerceAtMost(Int.MAX_VALUE.toLong())
            add(Attribute(StateAttributes.DROPPED_COUNT_PREFIX + state.name, count.toString()))
        }
        state.ownLimit?.let { add(Attribute(StateAttributes.CHANGE_LIMIT_PREFIX + state.name, it.toString())) }
        val finalValue = state.finalValue
        if (state.refused > 0 && finalValue != null) {
            add(Attribute(StateAttributes.FINAL_VALUE_PREFIX + state.name, finalValue.text))
            if (finalValue.generated) {
                add(Attribute(StateAttributes.FINAL_VALUE_TYPE_PREFIX + state.name, StateAttributes.VALUE_TYPE_SYSTEM))
            }
            add(Attribute(StateAttributes.FINAL_SEQ_PREFIX + state.name, state.lastSeqInPart.toString()))
        }
    }
}

/**
 * Adds the limits that were hit. These are available even without a close record, because each limit is journaled as
 * soon as it first rejects a change.
 */
private fun MutableList<Attribute>.addLimitsReached(limits: List<StateJournalRecord.LimitReached>) {
    for (limit in limits) {
        val name = limit.stateName
        val key = if (name == null) StateAttributes.GLOBAL_CHANGE_LIMIT else StateAttributes.CHANGE_LIMIT_PREFIX + name
        add(Attribute(key, limit.limit.toString()))
    }
}

private fun StateJournalRecord.Change.toEvent(): SpanEvent {
    val eventAttributes = ArrayList<Attribute>(attributes.size + 3)
    eventAttributes.add(Attribute(StateAttributes.SEQ, seq.toString()))
    eventAttributes.add(Attribute(StateAttributes.NEW_VALUE, value.text))
    if (value.generated) {
        eventAttributes.add(Attribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM))
    }
    for ((key, attributeValue) in attributes) {
        eventAttributes.add(Attribute(key, attributeValue))
    }
    return SpanEvent(
        name = StateAttributes.CHANGE_EVENT_NAME_PREFIX + name,
        timestampNanos = timeMs.millisToNanos(),
        attributes = eventAttributes,
    )
}

private fun ByteArray.toHex(offset: Int, count: Int): String {
    val chars = CharArray(count * 2)
    for (i in 0 until count) {
        val byte = this[offset + i].toInt() and BYTE_MASK
        chars[i * 2] = HEX[byte ushr HIGH_NIBBLE_SHIFT]
        chars[i * 2 + 1] = HEX[byte and NIBBLE_MASK]
    }
    return String(chars)
}
