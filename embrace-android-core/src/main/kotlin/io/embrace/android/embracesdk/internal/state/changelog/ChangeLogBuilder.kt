package io.embrace.android.embracesdk.internal.state.changelog

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Turns a read journal plus the part's session span into the `emb-states` span. The output depends only on its inputs (no clock, no
 * random ids), so rebuilding the same part yields an identical span.
 *
 * With a close record the span gets drop counts, limit attributes and final values. Without one it is marked truncated, lists the
 * limits found in limit records and ends with an error status, like other spans recovered from a dead process.
 */
class ChangeLogBuilder {

    /**
     * Builds the `emb-states` span for [partSpan]; null when that span lacks a session part id or start time.
     */
    fun build(journal: ReadJournal, partSpan: Span): Span? {
        val spanAttributes = partSpan.attributes.orEmpty()
        val partId = spanAttributes.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)?.takeIf { it.isNotEmpty() }
            ?: return null
        val startTimeNanos = partSpan.startTimeNanos ?: return null
        val close = journal.close
        val ids = idsFor(partId)
        val attributes = ArrayList<Attribute>()
        attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
        attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
        spanAttributes.findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)?.takeIf { it.isNotEmpty() }?.let {
            attributes.add(Attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, it))
        }
        attributes.add(Attribute(EmbSessionAttributes.EMB_SESSION_PART_ID, partId))
        spanAttributes.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID)?.let {
            attributes.add(Attribute(EmbSessionAttributes.EMB_USER_SESSION_ID, it))
        }
        addOpening(attributes, journal.opening)
        if (close == null) {
            addCutShort(attributes, journal.limits)
        } else {
            addClose(attributes, close)
        }
        return Span(
            traceId = ids.first,
            spanId = ids.second,
            parentSpanId = OtelIds.INVALID_SPAN_ID,
            name = StateAttributes.CHANGE_LOG_SPAN_NAME.toEmbraceObjectName(),
            startTimeNanos = startTimeNanos,
            endTimeNanos = partSpan.endTimeNanos,
            status = if (close == null) Span.Status.ERROR else Span.Status.UNSET,
            events = journal.changes.map(::event),
            attributes = attributes,
            links = null,
        )
    }

    private fun addOpening(attributes: MutableList<Attribute>, opening: JournalRecord.Opening) {
        attributes.add(Attribute(StateAttributes.INITIAL_SEQ, opening.seq.toString()))
        opening.values.forEach { (name, value) ->
            addValue(attributes, StateAttributes.INITIAL_VALUE_PREFIX, StateAttributes.INITIAL_VALUE_TYPE_PREFIX, name, value)
        }
        opening.notInSessionCounts.filter { it.count > 0 }.forEach {
            attributes.add(Attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + it.name, it.count.toString()))
        }
    }

    private fun addClose(attributes: MutableList<Attribute>, close: JournalRecord.Close) {
        if (close.refusedTotal > 0) {
            attributes.add(Attribute(StateAttributes.DROPPED_CHANGES, close.refusedTotal.toString()))
        }
        close.globalLimit?.let { attributes.add(Attribute(StateAttributes.GLOBAL_CHANGE_LIMIT, it.toString())) }
        close.states.forEach { state ->
            val dropped = (state.refused.toLong() + state.dropped).coerceAtMost(Int.MAX_VALUE.toLong())
            if (dropped > 0) {
                attributes.add(Attribute(StateAttributes.DROPPED_COUNT_PREFIX + state.name, dropped.toString()))
            }
            state.ownLimit?.let { attributes.add(Attribute(StateAttributes.CHANGE_LIMIT_PREFIX + state.name, it.toString())) }
            state.finalValue?.let {
                addValue(attributes, StateAttributes.FINAL_VALUE_PREFIX, StateAttributes.FINAL_VALUE_TYPE_PREFIX, state.name, it)
            }
            state.finalSeq?.let { attributes.add(Attribute(StateAttributes.FINAL_SEQ_PREFIX + state.name, it.toString())) }
        }
    }

    /**
     * Attributes for a journal without a close record: one limit attribute per distinct limit record (first value wins), the truncated
     * flag, and the same error status recovered spans receive.
     */
    private fun addCutShort(attributes: MutableList<Attribute>, limits: List<JournalRecord.Limit>) {
        val stated = HashSet<String?>()
        limits.forEach { limit ->
            if (stated.add(limit.name)) {
                val key = limit.name?.let { StateAttributes.CHANGE_LIMIT_PREFIX + it } ?: StateAttributes.GLOBAL_CHANGE_LIMIT
                attributes.add(Attribute(key, limit.limit.toString()))
            }
        }
        attributes.add(Attribute(StateAttributes.TRUNCATED, true.toString()))
        attributes.add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
    }

    private fun addValue(attributes: MutableList<Attribute>, valuePrefix: String, typePrefix: String, name: String, value: StateValue) {
        attributes.add(Attribute(valuePrefix + name, value.text))
        if (value.generated) {
            attributes.add(Attribute(typePrefix + name, StateAttributes.VALUE_TYPE_SYSTEM))
        }
    }

    private fun event(change: JournalRecord.Change): SpanEvent {
        val attributes = ArrayList<Attribute>(2 + change.attributes.size)
        attributes.add(Attribute(StateAttributes.SEQ, change.seq.toString()))
        attributes.add(Attribute(StateAttributes.NEW_VALUE, change.value.text))
        if (change.value.generated) {
            attributes.add(Attribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM))
        }
        change.attributes.forEach { (key, value) -> attributes.add(Attribute(key, value)) }
        return SpanEvent(
            name = StateAttributes.CHANGE_EVENT_PREFIX + change.name,
            timestampNanos = TimeUnit.MILLISECONDS.toNanos(change.timestampMs),
            attributes = attributes,
        )
    }

    /**
     * Derives stable ids by hashing `states:` plus [partId] with SHA-256; bytes 0-15 form the trace id and bytes 16-23 the span id.
     */
    private fun idsFor(partId: String): Pair<String, String> {
        val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
        return digest.toHex(0, TRACE_ID_BYTES) to digest.toHex(TRACE_ID_BYTES, TRACE_ID_BYTES + SPAN_ID_BYTES)
    }

    private fun ByteArray.toHex(from: Int, to: Int): String {
        val builder = StringBuilder((to - from) * 2)
        for (index in from until to) {
            val value = this[index].toInt() and 0xFF
            builder.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    private operator fun JournalRecord.NamedValue.component1(): String = name

    private operator fun JournalRecord.NamedValue.component2(): StateValue = value

    private companion object {
        const val TRACE_ID_BYTES = 16
        const val SPAN_ID_BYTES = 8
        const val HEX = "0123456789abcdef"
    }
}
