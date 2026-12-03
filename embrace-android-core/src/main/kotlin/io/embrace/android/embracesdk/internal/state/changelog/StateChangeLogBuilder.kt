@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.state.changelog

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.state.DecodedStateJournal
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.security.MessageDigest

/**
 * Builds the one span that carries a session part's state changes from the part's journal: every state's value as the
 * part opened, an event for each change the journal lists, and what the journal says it does not list.
 *
 * The span is made here and goes straight into the part's payload. It never passes through the OpenTelemetry pipeline,
 * so it bypasses app-registered processors and exporters as well as the event cap of recording spans.
 *
 * The output is a pure function of its inputs, so re-reading a part yields an identical span.
 */
internal class StateChangeLogBuilder {

    /**
     * Builds the state span for the part described by [sessionPartSpan]. Returns null if that span lacks what the
     * change log takes from it: the part's id and the part's start.
     */
    fun build(journal: DecodedStateJournal, sessionPartSpan: Span): Span? {
        val sessionAttributes = sessionPartSpan.attributes.orEmpty()
        val sessionPartId = sessionAttributes.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)
        val startTimeNanos = sessionPartSpan.startTimeNanos
        if (sessionPartId.isNullOrEmpty() || startTimeNanos == null) {
            return null
        }
        val endTimeNanos = checkNotNull(sessionPartSpan.endTimeNanos) { "The session part span has no end" }
        val digest = MessageDigest.getInstance(ID_DIGEST).digest((ID_SEED + sessionPartId).toByteArray(Charsets.UTF_8))
        // a journal with no close did not have the end of its part recorded, however that came about
        val cutShort = journal.close == null
        return Span(
            traceId = digest.toHex(0, TRACE_ID_BYTES),
            spanId = digest.toHex(TRACE_ID_BYTES, SPAN_ID_BYTES),
            parentSpanId = OtelIds.INVALID_SPAN_ID,
            name = StateAttributes.CHANGE_LOG_SPAN_NAME.toEmbraceObjectName(),
            startTimeNanos = startTimeNanos,
            endTimeNanos = endTimeNanos,
            status = if (cutShort) Span.Status.ERROR else Span.Status.UNSET,
            events = journal.changes.map(::eventOf),
            attributes = attributesOf(journal, sessionAttributes),
            // nothing links to this span or from it
            links = null,
        )
    }

    private fun attributesOf(journal: DecodedStateJournal, sessionAttributes: List<Attribute>): List<Attribute> {
        val attributes = ArrayList<Attribute>()
        attributes += Attribute(EmbType.State.key, EmbType.State.value)
        attributes += Attribute(PrivateSpan.key, PrivateSpan.value)
        // the tracer normally adds these ids; this span bypasses it, so copy them
        COPIED_IDS.forEach { key ->
            sessionAttributes.findAttributeValue(key)?.let { attributes += Attribute(key, it) }
        }
        attributes += Attribute(StateAttributes.INITIAL_SEQUENCE, journal.opening.sequence.toString())
        journal.opening.values.forEach { value ->
            attributes.addValue(StateAttributes.INITIAL_VALUE_PREFIX, StateAttributes.INITIAL_VALUE_TYPE_PREFIX, value)
        }
        journal.opening.notInSessionCounts.forEach { count ->
            if (count.count > 0) {
                attributes += Attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + count.name, count.count.toString())
            }
        }
        val close = journal.close
        if (close == null) {
            // the counts and final values are written as a part closes, so all a cut journal can say is which limits were reached
            attributes += Attribute(StateAttributes.TRUNCATED, true.toString())
            attributes += Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value)
            // a limit is stated once, also where the file holds its record twice
            journal.limits.distinctBy { it.name }.forEach { limit ->
                val key = limit.name?.let { StateAttributes.CHANGE_LIMIT_PREFIX + it } ?: StateAttributes.GLOBAL_CHANGE_LIMIT
                attributes += Attribute(key, limit.limit.toString())
            }
        } else {
            attributes.addClose(close)
        }
        return attributes
    }

    private fun MutableList<Attribute>.addClose(close: StateJournalRecord.Close) {
        if (close.refusedChanges > 0) {
            this += Attribute(StateAttributes.DROPPED_CHANGES, close.refusedChanges.toString())
        }
        close.globalLimit?.let { this += Attribute(StateAttributes.GLOBAL_CHANGE_LIMIT, it.toString()) }
        close.tallies.forEach { tally ->
            val unlisted = minOf(tally.refusedChanges.toLong() + tally.reportedDrops, Int.MAX_VALUE.toLong())
            if (unlisted > 0) {
                this += Attribute(StateAttributes.DROPPED_COUNT_PREFIX + tally.name, unlisted.toString())
            }
            tally.changeLimit?.let { this += Attribute(StateAttributes.CHANGE_LIMIT_PREFIX + tally.name, it.toString()) }
            tally.finalValue?.let { addValue(StateAttributes.FINAL_VALUE_PREFIX, StateAttributes.FINAL_VALUE_TYPE_PREFIX, it) }
            tally.finalSequence?.let { this += Attribute(StateAttributes.FINAL_SEQUENCE_PREFIX + tally.name, it.toString()) }
        }
    }

    private fun MutableList<Attribute>.addValue(valuePrefix: String, typePrefix: String, value: StateValue) {
        this += Attribute(valuePrefix + value.name, value.value)
        if (value.generated) {
            this += Attribute(typePrefix + value.name, StateAttributes.VALUE_TYPE_SYSTEM)
        }
    }

    private fun eventOf(change: StateJournalRecord.Change): SpanEvent {
        val attributes = ArrayList<Attribute>(EVENT_ATTRIBUTES + change.attributes.size / 2)
        attributes += Attribute(StateAttributes.SEQUENCE, change.sequence.toString())
        attributes += Attribute(StateAttributes.NEW_VALUE, change.value)
        if (change.generated) {
            attributes += Attribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM)
        }
        for (position in 0 until change.attributes.size - 1 step 2) {
            attributes += Attribute(change.attributes[position], change.attributes[position + 1])
        }
        return SpanEvent(
            name = StateAttributes.CHANGE_LOG_EVENT_PREFIX + change.name,
            timestampNanos = change.timestampMs.millisToNanos(),
            attributes = attributes,
        )
    }

    private fun ByteArray.toHex(offset: Int, count: Int): String {
        val hex = StringBuilder(count * 2)
        for (index in offset until offset + count) {
            val byte = this[index].toInt() and BYTE_MASK
            hex.append(HEX_DIGITS[byte ushr HALF_BYTE_BITS]).append(HEX_DIGITS[byte and LOW_HALF_MASK])
        }
        return hex.toString()
    }

    private companion object {
        const val ID_DIGEST = "SHA-256"

        // the ids are worked out from this followed by the part's id, and must not change once released: a reader that
        // has seen a part once has to recognize it when it is delivered again
        const val ID_SEED = "states:"
        const val TRACE_ID_BYTES = 16
        const val SPAN_ID_BYTES = 8
        const val EVENT_ATTRIBUTES = 3
        const val HEX_DIGITS = "0123456789abcdef"
        const val BYTE_MASK = 0xFF
        const val HALF_BYTE_BITS = 4
        const val LOW_HALF_MASK = 0x0F

        val COPIED_IDS = listOf(
            EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
            EmbSessionAttributes.EMB_SESSION_PART_ID,
            EmbSessionAttributes.EMB_USER_SESSION_ID,
        )
    }
}
