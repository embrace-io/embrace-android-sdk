package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateValue
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Turns a session part's journal into the span delivered with the part. Building reads no clock and no random source, so the
 * same journal and session part span always give the same span.
 */
object ChangeLogBuilder {

    private const val KEY_TYPE = "emb.type"
    private const val KEY_PRIVATE = "emb.private"
    private const val KEY_ERROR_CODE = "emb.error_code"
    private const val KEY_PROCESS_ID = "emb.process_identifier"
    private const val KEY_PART_ID = "emb.session_part_id"
    private const val KEY_USER_SESSION_ID = "emb.user_session_id"
    private const val ROOT_PARENT = "0000000000000000"

    /**
     * Builds the change log span for [journal], taking its ids and times from [sessionPartSpan]. Returns null when the
     * session part span has no part id to derive the span's ids from.
     */
    fun build(journal: ReadJournal, sessionPartSpan: Span): Span? {
        val spanAttrs = sessionPartSpan.attributes.orEmpty()
        val partId = spanAttrs.lastOrNull { it.key == KEY_PART_ID }?.data?.takeIf { it.isNotEmpty() } ?: return null
        val (traceId, spanId) = idsFor(partId)
        val truncated = journal.cutShort
        val attrs = ArrayList<Attribute>()
        attrs.add(Attribute(KEY_TYPE, "state"))
        attrs.add(Attribute(KEY_PRIVATE, "true"))
        listOf(KEY_PROCESS_ID, KEY_PART_ID, KEY_USER_SESSION_ID).forEach { key ->
            spanAttrs.lastOrNull { it.key == key }?.let { attrs.add(Attribute(key, it.data)) }
        }
        addOpening(attrs, journal.open)
        journal.limits.forEach { limit ->
            val key = limit.name?.let { StateAttributes.CHANGE_LIMIT_PREFIX + it } ?: StateAttributes.GLOBAL_CHANGE_LIMIT
            attrs.add(Attribute(key, limit.limit.toString()))
        }
        val close = journal.close
        if (truncated || close == null) {
            attrs.add(Attribute(StateAttributes.TRUNCATED, "true"))
            attrs.add(Attribute(KEY_ERROR_CODE, "failure"))
        } else {
            addClosing(attrs, close)
        }
        return Span(
            traceId = traceId,
            spanId = spanId,
            parentSpanId = ROOT_PARENT,
            name = StateAttributes.CHANGE_LOG_SPAN_NAME,
            startTimeNanos = sessionPartSpan.startTimeNanos,
            endTimeNanos = sessionPartSpan.endTimeNanos,
            status = if (truncated) Span.Status.ERROR else Span.Status.UNSET,
            events = journal.changes.map(::eventOf),
            attributes = attrs,
            links = null,
        )
    }

    private fun addOpening(attrs: MutableList<Attribute>, open: OpenRecord) {
        attrs.add(Attribute(StateAttributes.INITIAL_SEQ, open.seq.toString()))
        open.values.forEach { (name, value) ->
            attrs.add(Attribute(StateAttributes.INITIAL_VALUE_PREFIX + name, value.text))
            if (value.generated) {
                attrs.add(Attribute(StateAttributes.INITIAL_VALUE_TYPE_PREFIX + name, StateAttributes.SYSTEM))
            }
        }
        open.notInSession.filter { it.second > 0 }.forEach { (name, count) ->
            attrs.add(Attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + name, count.toString()))
        }
    }

    private fun addClosing(attrs: MutableList<Attribute>, close: CloseRecord) {
        if (close.refusedTotal > 0) {
            attrs.add(Attribute(StateAttributes.DROPPED_CHANGES, close.refusedTotal.toString()))
        }
        close.states.forEach { state ->
            val dropped = saturatedSum(state.refused, state.dropped)
            if (dropped > 0) {
                attrs.add(Attribute(StateAttributes.DROPPED_COUNT_PREFIX + state.name, dropped.toString()))
            }
            if (state.refused > 0) {
                state.finalValue?.let { value -> addValue(attrs, state.name, value) }
                state.finalSeq?.let { attrs.add(Attribute(StateAttributes.FINAL_SEQ_PREFIX + state.name, it.toString())) }
            }
        }
    }

    private fun eventOf(change: ChangeRecord): SpanEvent {
        val eventAttrs = ArrayList<Attribute>(change.attributes.size + 3)
        eventAttrs.add(Attribute(StateAttributes.SEQ, change.seq.toString()))
        eventAttrs.add(Attribute(StateAttributes.NEW_VALUE, change.value.text))
        if (change.value.generated) {
            eventAttrs.add(Attribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.SYSTEM))
        }
        change.attributes.forEach { (key, value) -> eventAttrs.add(Attribute(key, value)) }
        return SpanEvent(
            name = StateAttributes.CHANGE_LOG_EVENT_PREFIX + change.name,
            timestampNanos = TimeUnit.MILLISECONDS.toNanos(change.timeMs),
            attributes = eventAttrs,
        )
    }

    private fun addValue(attrs: MutableList<Attribute>, name: String, value: StateValue) {
        attrs.add(Attribute(StateAttributes.FINAL_VALUE_PREFIX + name, value.text))
        if (value.generated) {
            attrs.add(Attribute(StateAttributes.FINAL_VALUE_TYPE_PREFIX + name, StateAttributes.SYSTEM))
        }
    }

    private fun saturatedSum(a: Int, b: Int): Int = (a.toLong() + b.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /**
     * The trace id and span id of the change log for the session part with id [partId]: the first 16 and next 8 bytes of a
     * SHA-256 over "states:" followed by the part id, in lower-case hex.
     */
    fun idsFor(partId: String): Pair<String, String> {
        val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
        return hex(digest, 0, 16) to hex(digest, 16, 8)
    }

    private fun hex(bytes: ByteArray, from: Int, count: Int): String {
        val sb = StringBuilder(count * 2)
        for (i in from until from + count) {
            val b = bytes[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4])
            sb.append(HEX[b and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
