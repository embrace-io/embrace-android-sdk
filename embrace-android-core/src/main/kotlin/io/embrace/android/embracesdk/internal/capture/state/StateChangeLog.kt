package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalContents
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import java.security.MessageDigest

private const val TRACE_ID_BYTES = 16
private const val SPAN_ID_BYTES = 8
private const val ID_SEED_PREFIX = "states:"
private const val HEX = "0123456789abcdef"

/**
 * Builds the span that carries a session part's state changes from the part's journal, or returns null if [sessionPartSpan]
 * cannot give it an identity.
 *
 * The span is made here rather than through the tracer, so it only ever exists in the payload, and it is the same span however
 * many times the same part is read: its IDs are derived from the part's ID, and nothing else about it is generated.
 */
internal fun StateJournalContents.toChangeLogSpan(sessionPartSpan: Span): Span? {
    val partAttributes = sessionPartSpan.attributes ?: return null
    val partId = partAttributes.valueOf(EmbSessionAttributes.EMB_SESSION_PART_ID)
    if (partId.isNullOrEmpty()) {
        return null
    }
    val digest = MessageDigest.getInstance("SHA-256").digest((ID_SEED_PREFIX + partId).toByteArray(Charsets.UTF_8))
    val cutShort = close == null

    val attributes = ArrayList<Attribute>()
    attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
    attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
    for (key in COPIED_IDS) {
        partAttributes.valueOf(key)?.let { attributes.add(Attribute(key, it)) }
    }
    attributes.add(Attribute(StateAttributes.INITIAL_SEQ, opening.sequence.toString()))
    for (named in opening.values) {
        attributes.addValue(StateAttributes.INITIAL_VALUE_PREFIX, StateAttributes.INITIAL_VALUE_TYPE_PREFIX, named.name, named.value)
    }
    for (count in opening.notInSessionCounts) {
        if (count.count > 0) {
            attributes.add(Attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + count.name, count.count.toString()))
        }
    }
    val ended = close
    if (ended == null) {
        attributes.addLimitsReached(limits)
        attributes.add(Attribute(StateAttributes.TRUNCATED, StateAttributes.TRUE))
        attributes.add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
    } else {
        attributes.addClose(ended)
    }

    return Span(
        traceId = digest.toHex(0, TRACE_ID_BYTES),
        spanId = digest.toHex(TRACE_ID_BYTES, SPAN_ID_BYTES),
        parentSpanId = OtelIds.INVALID_SPAN_ID,
        name = StateAttributes.CHANGE_LOG_SPAN_FULL_NAME,
        startTimeNanos = sessionPartSpan.startTimeNanos,
        endTimeNanos = sessionPartSpan.endTimeNanos,
        status = if (cutShort) Span.Status.ERROR else Span.Status.UNSET,
        events = changes.map(StateJournalRecord.Change::toEvent),
        attributes = attributes,
        links = null,
    )
}

/**
 * Replays the journal to what it last listed for each state, or returns null if the journal lists no value at all.
 */
internal fun StateJournalContents.toDeadProcessStamp(): DeadProcessStateStamp? {
    val latest = LinkedHashMap<String, StateValue>()
    for (named in opening.values) {
        latest[named.name] = named.value
    }
    for (change in changes) {
        latest[change.name] = change.value
    }
    if (latest.isEmpty()) {
        return null
    }
    val stale = when {
        // nothing after the point where writing stopped is known, and neither is anything once the shared limit was reached
        stoppedWhileRunning || limits.any { it.name == null } -> latest.keys.toSet()
        else -> limits.mapNotNullTo(HashSet()) { limit -> limit.name?.takeIf(latest::containsKey) }
    }
    return DeadProcessStateStamp(latest.keys.toList(), latest.values.toList(), highestSequence, stale)
}

/**
 * For a span still open when its process died: sets its end sequence number to the journal's highest known number, except
 * when the span's start number is already that high.
 */
internal fun Span.endedUnder(highestSequence: Long): Span {
    val started = attributes?.valueOf(StateAttributes.SEQ)?.toLongOrNull() ?: 0L
    if (highestSequence <= started) {
        return this
    }
    val withoutEnd = attributes?.filterNot { it.key == StateAttributes.END_SEQ } ?: emptyList()
    return copy(attributes = withoutEnd + Attribute(StateAttributes.END_SEQ, highestSequence.toString()))
}

private val COPIED_IDS = arrayOf(
    EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
    EmbSessionAttributes.EMB_SESSION_PART_ID,
    EmbSessionAttributes.EMB_USER_SESSION_ID,
)

private fun StateJournalRecord.Change.toEvent(): SpanEvent {
    val eventAttributes = ArrayList<Attribute>(attributes.size + 3)
    eventAttributes.add(Attribute(StateAttributes.SEQ, sequence.toString()))
    eventAttributes.add(Attribute(StateAttributes.NEW_VALUE, value.text))
    if (value.generated) {
        eventAttributes.add(Attribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.SYSTEM_VALUE_TYPE))
    }
    for ((key, attributeValue) in attributes) {
        eventAttributes.add(Attribute(key, attributeValue))
    }
    return SpanEvent(
        name = StateAttributes.CHANGE_LOG_EVENT_PREFIX + name,
        timestampNanos = timeMs.millisToNanos(),
        attributes = eventAttributes,
    )
}

private fun MutableList<Attribute>.addValue(prefix: String, typePrefix: String, name: String, value: StateValue) {
    add(Attribute(prefix + name, value.text))
    if (value.generated) {
        add(Attribute(typePrefix + name, StateAttributes.SYSTEM_VALUE_TYPE))
    }
}

private fun MutableList<Attribute>.addLimitsReached(limits: List<StateJournalRecord.LimitReached>) {
    for (limit in limits) {
        val name = limit.name
        if (name == null) {
            add(Attribute(StateAttributes.GLOBAL_CHANGE_LIMIT, limit.limit.toString()))
        } else {
            add(Attribute(StateAttributes.CHANGE_LIMIT_PREFIX + name, limit.limit.toString()))
        }
    }
}

private fun MutableList<Attribute>.addClose(close: StateJournalRecord.Close) {
    if (close.refusedChanges > 0) {
        add(Attribute(StateAttributes.DROPPED_CHANGES, close.refusedChanges.toString()))
    }
    close.globalLimit?.let { add(Attribute(StateAttributes.GLOBAL_CHANGE_LIMIT, it.toString())) }
    for (tally in close.states) {
        val notListed = tally.refusedChanges.toLong() + tally.reportedDrops
        if (notListed > 0) {
            val capped = if (notListed > Int.MAX_VALUE) Int.MAX_VALUE.toLong() else notListed
            add(Attribute(StateAttributes.DROPPED_COUNT_PREFIX + tally.name, capped.toString()))
        }
        tally.limit?.let { add(Attribute(StateAttributes.CHANGE_LIMIT_PREFIX + tally.name, it.toString())) }
        tally.finalValue?.let {
            addValue(StateAttributes.FINAL_VALUE_PREFIX, StateAttributes.FINAL_VALUE_TYPE_PREFIX, tally.name, it)
        }
        tally.finalSequence?.let { add(Attribute(StateAttributes.FINAL_SEQ_PREFIX + tally.name, it.toString())) }
    }
}

private fun List<Attribute>.valueOf(key: String): String? = firstOrNull { it.key == key }?.data

private fun ByteArray.toHex(offset: Int, count: Int): String {
    val chars = CharArray(count * 2)
    for (i in 0 until count) {
        val byte = this[offset + i].toInt() and 0xFF
        chars[i * 2] = HEX[byte ushr 4]
        chars[i * 2 + 1] = HEX[byte and 0x0F]
    }
    return String(chars)
}
