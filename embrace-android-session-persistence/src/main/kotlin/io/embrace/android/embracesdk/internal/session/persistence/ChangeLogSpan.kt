package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateValue
import java.security.MessageDigest

/**
 * Builds a session part's change log span (`emb-states`) from its journal, whether the part ended normally or its process died.
 * It uses no clock or random ids, so building it twice gives the same span.
 *
 * @param readout what the part's journal held
 * @param sessionSpan the part's session part span, from which the change log takes its times and ids
 */
fun buildChangeLogSpan(readout: StateJournalReadout, sessionSpan: Span): Span? {
    val open = readout.open ?: return null
    val partId = sessionSpan.attributeValue(SESSION_PART_ID) ?: return null
    val attributes = ArrayList<Attribute>()
    attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
    attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
    COPIED_IDS.forEach { key -> sessionSpan.attributeValue(key)?.let { attributes.add(Attribute(key, it)) } }
    attributes.addOpening(open)
    val close = readout.close
    if (readout.truncated || close == null) {
        attributes.addCutShort(readout)
    } else {
        attributes.addClosing(close)
    }

    val (traceId, spanId) = changeLogIds(partId)
    return Span(
        traceId = traceId,
        spanId = spanId,
        parentSpanId = INVALID_SPAN_ID,
        name = StateNames.CHANGE_LOG_SPAN_NAME,
        startTimeNanos = sessionSpan.startTimeNanos,
        endTimeNanos = sessionSpan.endTimeNanos,
        status = if (readout.truncated) Span.Status.ERROR else Span.Status.UNSET,
        events = readout.changes.map(::changeEvent),
        attributes = attributes,
    )
}

/**
 * The state at the start of the part: the sequence number, each value, and each state's count of changes made outside a session part.
 */
private fun MutableList<Attribute>.addOpening(open: JournalRecord.Open) {
    add(Attribute(StateNames.INITIAL_SEQ, open.seq.toString()))
    open.values.forEach { (name, value) ->
        addValue(StateNames.INITIAL_VALUE_PREFIX, StateNames.INITIAL_VALUE_TYPE_PREFIX, name, value)
    }
    open.notInSessionCounts.forEach { (name, count) ->
        if (count > 0) add(Attribute(StateNames.NOT_IN_SESSION_COUNT_PREFIX + name, count.toString()))
    }
}

/**
 * An incomplete change log: marked as such, completed as a failure, and listing each limit reached, without counts or final values.
 */
private fun MutableList<Attribute>.addCutShort(readout: StateJournalReadout) {
    add(Attribute(StateNames.TRUNCATED, "true"))
    readout.limits.forEach { limit ->
        val key = limit.name?.let { StateNames.CHANGE_LIMIT_PREFIX + it } ?: StateNames.GLOBAL_CHANGE_LIMIT
        add(Attribute(key, limit.limit.toString()))
    }
    add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
}

/**
 * The closing summary: the count of changes refused by a limit, the global limit if it refused one, and for each state with a
 * nonzero count its count, its own limit if that refused a change, its final value and the sequence number of its last change.
 */
private fun MutableList<Attribute>.addClosing(close: JournalRecord.Close) {
    if (close.droppedChanges > 0) {
        add(Attribute(StateNames.DROPPED_CHANGES, close.droppedChanges.toString()))
    }
    close.globalLimit?.let { add(Attribute(StateNames.GLOBAL_CHANGE_LIMIT, it.toString())) }
    close.states.forEach { state ->
        add(Attribute(StateNames.DROPPED_COUNT_PREFIX + state.name, state.count.toString()))
        state.limit?.let { add(Attribute(StateNames.CHANGE_LIMIT_PREFIX + state.name, it.toString())) }
        addValue(StateNames.FINAL_VALUE_PREFIX, StateNames.FINAL_VALUE_TYPE_PREFIX, state.name, state.finalValue)
        state.finalSeq?.let { add(Attribute(StateNames.FINAL_SEQ_PREFIX + state.name, it.toString())) }
    }
}

private fun changeEvent(change: JournalRecord.Change): SpanEvent {
    val eventAttributes = ArrayList<Attribute>(3 + change.attributes.size)
    eventAttributes.add(Attribute(StateNames.SEQ, change.seq.toString()))
    eventAttributes.add(Attribute(StateNames.NEW_VALUE, change.value.text))
    if (change.value.system) {
        eventAttributes.add(Attribute(StateNames.NEW_VALUE_TYPE, StateNames.SYSTEM))
    }
    change.attributes.forEach { (key, value) -> eventAttributes.add(Attribute(key, value)) }
    return SpanEvent(
        name = StateNames.CHANGE_EVENT_PREFIX + change.name,
        timestampNanos = change.timeMs * NANOS_PER_MS,
        attributes = eventAttributes,
    )
}

/**
 * The change log's trace id and span id, derived from a SHA-256 of `states:` plus the part id (UTF-8): the first 16 bytes are the
 * trace id and the next 8 are the span id, as lowercase hex.
 */
fun changeLogIds(sessionPartId: String): Pair<String, String> {
    val digest = MessageDigest.getInstance("SHA-256").digest("states:$sessionPartId".toByteArray(Charsets.UTF_8))
    return digest.toHex(0, TRACE_ID_BYTES) to digest.toHex(TRACE_ID_BYTES, TRACE_ID_BYTES + SPAN_ID_BYTES)
}

private fun MutableList<Attribute>.addValue(prefix: String, typePrefix: String, name: String, value: StateValue) {
    add(Attribute(prefix + name, value.text))
    if (value.system) {
        add(Attribute(typePrefix + name, StateNames.SYSTEM))
    }
}

private fun Span.attributeValue(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

private fun ByteArray.toHex(from: Int, to: Int): String {
    val chars = CharArray((to - from) * 2)
    for (i in from until to) {
        val b = this[i].toInt() and 0xFF
        chars[(i - from) * 2] = HEX[b ushr 4]
        chars[(i - from) * 2 + 1] = HEX[b and 0x0F]
    }
    return String(chars)
}

private const val HEX = "0123456789abcdef"
private const val TRACE_ID_BYTES = 16
private const val SPAN_ID_BYTES = 8
private const val NANOS_PER_MS = 1_000_000L
private const val INVALID_SPAN_ID = "0000000000000000"
private const val SESSION_PART_ID = "emb.session_part_id"
private val COPIED_IDS = listOf("emb.process_identifier", SESSION_PART_ID, "emb.user_session_id")
