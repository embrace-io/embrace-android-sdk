@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.security.MessageDigest

/**
 * Builds a session part's change log span straight from its journal contents, without going through OpenTelemetry.
 *
 * Every field is a function of the journal and the part's own span (ids are hashed from the part id), so a part that
 * is delivered again yields an identical span.
 */
class StateChangeLogBuilder {

    /**
     * The change log for the part whose own span is [sessionPartSpan], or null if that span carries no part id or no start
     * time, either of which the change log takes from it.
     */
    fun build(contents: StateJournalContents, sessionPartSpan: Span): Span? {
        val spanAttributes = sessionPartSpan.attributes.orEmpty()
        val partId = spanAttributes.valueOf(EmbSessionAttributes.EMB_SESSION_PART_ID) ?: return null
        if (sessionPartSpan.startTimeNanos == null) {
            return null
        }
        val digest = MessageDigest.getInstance("SHA-256").digest((ID_PREFIX + partId).toByteArray(Charsets.UTF_8))
        val attributes = ArrayList<Attribute>()
        COPIED_IDS.forEach { key ->
            spanAttributes.valueOf(key)?.let { attributes.add(Attribute(key, it)) }
        }
        attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
        attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
        addOpening(contents, attributes)
        if (contents.cutShort) {
            addCutShort(contents, attributes)
        } else {
            addClose(contents, attributes)
        }
        return Span(
            traceId = digest.toHex(0, TRACE_ID_BYTES),
            spanId = digest.toHex(TRACE_ID_BYTES, TRACE_ID_BYTES + SPAN_ID_BYTES),
            parentSpanId = ROOT_PARENT_SPAN_ID,
            name = StateAttributeKeys.CHANGE_LOG_SPAN_NAME,
            startTimeNanos = sessionPartSpan.startTimeNanos,
            endTimeNanos = sessionPartSpan.endTimeNanos,
            status = if (contents.cutShort) Span.Status.ERROR else Span.Status.UNSET,
            events = contents.changes.take(MAX_EVENTS).map(::toEvent),
            attributes = attributes,
        )
    }

    private fun addOpening(contents: StateJournalContents, attributes: MutableList<Attribute>) {
        val opening = contents.opening
        attributes.add(Attribute(StateAttributeKeys.INITIAL_SEQ, opening.seq.toString()))
        opening.entries.forEach { entry ->
            addValue(attributes, StateAttributeKeys.INITIAL_VALUE_PREFIX, StateAttributeKeys.INITIAL_VALUE_TYPE_PREFIX, entry)
        }
        opening.notInSessionCounts.forEach { (name, count) ->
            if (count > 0) {
                attributes.add(Attribute(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX + name, count.toString()))
            }
        }
    }

    /**
     * Without a close there are no totals or final values to report; the limit records are all there is.
     */
    private fun addCutShort(contents: StateJournalContents, attributes: MutableList<Attribute>) {
        attributes.add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
        attributes.add(Attribute(StateAttributeKeys.TRUNCATED, "true"))
        contents.limits.forEach { limit ->
            val key = limit.stateName?.let { StateAttributeKeys.CHANGE_LIMIT_PREFIX + it } ?: StateAttributeKeys.GLOBAL_CHANGE_LIMIT
            if (attributes.none { it.key == key }) {
                attributes.add(Attribute(key, limit.limit.toString()))
            }
        }
    }

    private fun addClose(contents: StateJournalContents, attributes: MutableList<Attribute>) {
        val close = contents.close ?: return
        if (close.refusedTotal > 0) {
            attributes.add(Attribute(StateAttributeKeys.DROPPED_CHANGES, close.refusedTotal.toString()))
        }
        close.states.forEach { state ->
            val dropped = state.refused.toLong() + state.drops
            if (dropped > 0) {
                attributes.add(Attribute(StateAttributeKeys.DROPPED_COUNT_PREFIX + state.name, dropped.toString()))
            }
            state.ownLimit?.let { attributes.add(Attribute(StateAttributeKeys.CHANGE_LIMIT_PREFIX + state.name, it.toString())) }
            state.finalValue?.let {
                addValue(attributes, StateAttributeKeys.FINAL_VALUE_PREFIX, StateAttributeKeys.FINAL_VALUE_TYPE_PREFIX, it)
            }
            state.finalSeq?.let { attributes.add(Attribute(StateAttributeKeys.FINAL_SEQ_PREFIX + state.name, it.toString())) }
        }
        close.globalLimit?.let { attributes.add(Attribute(StateAttributeKeys.GLOBAL_CHANGE_LIMIT, it.toString())) }
    }

    private fun addValue(attributes: MutableList<Attribute>, valuePrefix: String, typePrefix: String, entry: StateEntry) {
        attributes.add(Attribute(valuePrefix + entry.name, entry.value))
        if (entry.generated) {
            attributes.add(Attribute(typePrefix + entry.name, StateAttributeKeys.SYSTEM_VALUE_TYPE))
        }
    }

    private fun toEvent(change: StateJournalRecord.Change): SpanEvent {
        val attributes = ArrayList<Attribute>(change.attributes.size + 3)
        attributes.add(Attribute(StateAttributeKeys.SEQ, change.seq.toString()))
        attributes.add(Attribute(StateAttributeKeys.NEW_VALUE, change.value))
        if (change.generated) {
            attributes.add(Attribute(StateAttributeKeys.NEW_VALUE_TYPE, StateAttributeKeys.SYSTEM_VALUE_TYPE))
        }
        change.attributes.forEach { (key, value) -> attributes.add(Attribute(key, value)) }
        return SpanEvent(
            name = StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + change.name,
            timestampNanos = change.timeMs * NANOS_PER_MILLI,
            attributes = attributes,
        )
    }

    private fun List<Attribute>.valueOf(key: String): String? = firstOrNull { it.key == key }?.data

    private fun ByteArray.toHex(from: Int, to: Int): String {
        val builder = StringBuilder((to - from) * 2)
        for (index in from until to) {
            val byte = this[index].toInt() and BYTE_MASK
            builder.append(HEX_DIGITS[byte ushr NIBBLE_BITS]).append(HEX_DIGITS[byte and NIBBLE_MASK])
        }
        return builder.toString()
    }

    private companion object {
        const val ID_PREFIX = "states:"
        const val TRACE_ID_BYTES = 16
        const val SPAN_ID_BYTES = 8
        const val ROOT_PARENT_SPAN_ID = "0000000000000000"
        const val MAX_EVENTS = 10_000
        const val NANOS_PER_MILLI = 1_000_000L
        const val BYTE_MASK = 0xFF
        const val NIBBLE_MASK = 0x0F
        const val NIBBLE_BITS = 4
        const val HEX_DIGITS = "0123456789abcdef"

        val COPIED_IDS = listOf(
            EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
            EmbSessionAttributes.EMB_SESSION_PART_ID,
            EmbSessionAttributes.EMB_USER_SESSION_ID,
        )
    }
}
