@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChangeProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalCloseProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimitProto
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Builds the span that delivers a session part's journal: the opening values as attributes, followed by one span
 * event per journaled change.
 *
 * The span never goes through the tracer, so it reaches none of the app's receivers and no limit on a live span's
 * events applies. The result depends on its inputs alone (no clock, no randomness), so rebuilding it is idempotent.
 */
class StateChangeLogBuilderImpl : StateChangeLogBuilder {

    override fun build(contents: StateJournalContents, sessionPartSpan: Span): Span? {
        val partId = sessionPartSpan.attribute(EmbSessionAttributes.EMB_SESSION_PART_ID)
        val startTimeNanos = sessionPartSpan.startTimeNanos
        if (partId.isNullOrEmpty() || startTimeNanos == null) {
            return null
        }
        return build(contents, sessionPartSpan, partId, startTimeNanos)
    }

    override fun canBuildFor(sessionPartSpan: Span): Boolean =
        !sessionPartSpan.attribute(EmbSessionAttributes.EMB_SESSION_PART_ID).isNullOrEmpty() &&
            sessionPartSpan.startTimeNanos != null

    private fun build(contents: StateJournalContents, sessionPartSpan: Span, partId: String, startTimeNanos: Long): Span {
        val hash = MessageDigest.getInstance(ID_HASH).digest((ID_SEED_PREFIX + partId).toByteArray(Charsets.UTF_8))
        val close = contents.close
        return Span(
            traceId = hash.toHex(0, TRACE_ID_BYTES),
            spanId = hash.toHex(TRACE_ID_BYTES, TRACE_ID_BYTES + SPAN_ID_BYTES),
            parentSpanId = ROOT_PARENT_SPAN_ID,
            name = StateAttributes.CHANGE_LOG_SPAN_NAME,
            startTimeNanos = startTimeNanos,
            endTimeNanos = sessionPartSpan.endTimeNanos,
            status = if (close == null) Span.Status.ERROR else Span.Status.UNSET,
            events = contents.changes.map { it.toEvent() },
            attributes = attributes(contents, sessionPartSpan, close),
            links = null,
        )
    }

    private fun attributes(contents: StateJournalContents, sessionPartSpan: Span, close: StateJournalCloseProto?): List<Attribute> {
        val attributes = ArrayList<Attribute>()
        attributes.add(Attribute(EmbType.State.key, EmbType.State.value))
        attributes.add(Attribute(PrivateSpan.key, PrivateSpan.value))
        // ids common to all spans, which the tracer would have set
        sessionPartSpan.attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)?.takeIf(String::isNotEmpty)?.let {
            attributes.add(Attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, it))
        }
        attributes.copyFrom(sessionPartSpan, EmbSessionAttributes.EMB_SESSION_PART_ID)
        attributes.copyFrom(sessionPartSpan, EmbSessionAttributes.EMB_USER_SESSION_ID)

        val opening = contents.opening
        attributes.add(Attribute(StateAttributes.INITIAL_SEQUENCE, opening.sequence.toString()))
        opening.values.forEach { value ->
            if (value.generated) {
                attributes.add(Attribute(StateAttributes.INITIAL_VALUE_TYPE_PREFIX + value.name, StateAttributes.GENERATED_VALUE_TYPE))
            }
            attributes.add(Attribute(StateAttributes.INITIAL_VALUE_PREFIX + value.name, value.text))
        }
        opening.not_in_session_counts.forEach { count ->
            if (count.count > 0) {
                attributes.add(Attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + count.name, count.count.toString()))
            }
        }
        if (close != null) {
            attributes.addWhatWasNotListed(close)
        } else {
            attributes.addCutShort(contents.limits)
        }
        return attributes
    }

    /**
     * What a part that closed says of the changes its journal does not list.
     */
    private fun MutableList<Attribute>.addWhatWasNotListed(close: StateJournalCloseProto) {
        if (close.refused_changes > 0) {
            add(Attribute(StateAttributes.DROPPED_CHANGES, close.refused_changes.toString()))
        }
        close.global_limit?.let {
            add(Attribute(StateAttributes.GLOBAL_CHANGE_LIMIT, it.toString()))
        }
        close.tallies.forEach { tally ->
            val name = tally.name
            val notListed = (tally.refused_changes.toLong() + tally.reported_drops).coerceAtMost(Int.MAX_VALUE.toLong())
            if (notListed > 0) {
                add(Attribute(StateAttributes.DROPPED_COUNT_PREFIX + name, notListed.toString()))
            }
            tally.own_limit?.let {
                add(Attribute(StateAttributes.CHANGE_LIMIT_PREFIX + name, it.toString()))
            }
            tally.final_text?.let { text ->
                if (tally.final_generated) {
                    add(Attribute(StateAttributes.FINAL_VALUE_TYPE_PREFIX + name, StateAttributes.GENERATED_VALUE_TYPE))
                }
                add(Attribute(StateAttributes.FINAL_VALUE_PREFIX + name, text))
            }
            tally.final_sequence?.let {
                add(Attribute(StateAttributes.FINAL_SEQUENCE_PREFIX + name, it.toString()))
            }
        }
    }

    /**
     * A part whose close was never written has no counts, but its journal still shows each limit that was hit.
     */
    private fun MutableList<Attribute>.addCutShort(limits: List<StateJournalLimitProto>) {
        add(Attribute(StateAttributes.TRUNCATED, true.toString()))
        add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
        val stated = HashSet<String?>()
        limits.forEach { limit ->
            if (stated.add(limit.name)) {
                val key = limit.name?.let { StateAttributes.CHANGE_LIMIT_PREFIX + it } ?: StateAttributes.GLOBAL_CHANGE_LIMIT
                add(Attribute(key, limit.limit.toString()))
            }
        }
    }

    private fun StateJournalChangeProto.toEvent(): SpanEvent {
        val attributes = ArrayList<Attribute>(attributes.size + SDK_EVENT_ATTRIBUTES)
        attributes.add(Attribute(StateAttributes.SEQUENCE, sequence.toString()))
        attributes.add(Attribute(StateAttributes.NEW_VALUE, text))
        if (generated) {
            attributes.add(Attribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.GENERATED_VALUE_TYPE))
        }
        this.attributes.forEach { attributes.add(Attribute(it.key, it.value_)) }
        return SpanEvent(
            name = StateAttributes.CHANGE_EVENT_NAME_PREFIX + name,
            timestampNanos = TimeUnit.MILLISECONDS.toNanos(timestamp_ms),
            attributes = attributes,
        )
    }

    private fun MutableList<Attribute>.copyFrom(span: Span, key: String) {
        span.attribute(key)?.let { add(Attribute(key, it)) }
    }

    private fun Span.attribute(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

    private fun ByteArray.toHex(from: Int, until: Int): String {
        val builder = StringBuilder((until - from) * 2)
        for (index in from until until) {
            val byte = this[index].toInt() and BYTE_MASK
            builder.append(HEX_DIGITS[byte ushr HEX_DIGIT_BITS]).append(HEX_DIGITS[byte and LOW_DIGIT_MASK])
        }
        return builder.toString()
    }

    private companion object {
        const val ID_HASH = "SHA-256"
        const val ID_SEED_PREFIX = "states:"
        const val TRACE_ID_BYTES = 16
        const val SPAN_ID_BYTES = 8
        const val ROOT_PARENT_SPAN_ID = "0000000000000000"
        const val SDK_EVENT_ATTRIBUTES = 3
        const val HEX_DIGITS = "0123456789abcdef"
        const val HEX_DIGIT_BITS = 4
        const val BYTE_MASK = 0xFF
        const val LOW_DIGIT_MASK = 0x0F
    }
}
