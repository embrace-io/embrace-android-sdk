package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Builds a session part's change log span (`emb-states`) from the part's journal. It uses no clock or random ids, so
 * rebuilding from the same journal is deterministic.
 */
object StateChangeLog {

    /**
     * Builds the change log for [partSpan]'s part from [journal], or returns null if the span has no part id.
     */
    fun build(partSpan: Span, journal: StateJournal): Span? {
        val partAttrs = partSpan.attributes.orEmpty()
        val partId = partAttrs.valueOf(EmbSessionAttributes.EMB_SESSION_PART_ID)
        if (partId.isNullOrEmpty()) {
            return null
        }
        val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))

        val attrs = ArrayList<Attribute>()
        attrs.add(Attribute(EmbType.State.key, EmbType.State.value))
        attrs.add(Attribute(PrivateSpan.key, PrivateSpan.value))
        ID_KEYS.forEach { key -> partAttrs.valueOf(key)?.let { attrs.add(Attribute(key, it)) } }
        addOpening(attrs, journal)
        // each limit that was reached is stated, from its record, whether or not the part's end was recorded
        journal.limits.forEach { limit ->
            val key = limit.stateName?.let { AppStateKeys.CHANGE_LIMIT + it } ?: AppStateKeys.GLOBAL_CHANGE_LIMIT
            attrs.add(Attribute(key, limit.limit.toString()))
        }
        val whole = journal.isWhole
        if (whole) {
            addClose(attrs, journal)
        } else {
            attrs.add(Attribute(AppStateKeys.TRUNCATED, "true"))
            attrs.add(Attribute(ErrorCodeAttribute.Failure.key, ErrorCodeAttribute.Failure.value))
        }

        return Span(
            traceId = digest.hex(0, TRACE_ID_BYTES),
            spanId = digest.hex(TRACE_ID_BYTES, SPAN_ID_BYTES),
            parentSpanId = OtelIds.INVALID_SPAN_ID,
            name = AppStateKeys.CHANGE_LOG_SPAN,
            startTimeNanos = partSpan.startTimeNanos,
            endTimeNanos = partSpan.endTimeNanos,
            status = if (whole) Span.Status.UNSET else Span.Status.ERROR,
            events = journal.changes.map(::eventOf),
            attributes = attrs,
            links = null,
        )
    }

    private fun addOpening(attrs: MutableList<Attribute>, journal: StateJournal) {
        val open = journal.open
        attrs.add(Attribute(AppStateKeys.INITIAL_SEQ, open.initialSeq.toString()))
        open.values.forEach {
            attrs.add(Attribute(AppStateKeys.INITIAL_VALUE + it.name, it.value))
            if (it.generated) {
                attrs.add(Attribute(AppStateKeys.INITIAL_VALUE_TYPE + it.name, AppStateKeys.SYSTEM))
            }
        }
        open.notInSessionCounts.forEach {
            if (it.count > 0) {
                attrs.add(Attribute(AppStateKeys.NOT_IN_SESSION_COUNT + it.name, it.count.toString()))
            }
        }
    }

    private fun addClose(attrs: MutableList<Attribute>, journal: StateJournal) {
        val close = journal.close ?: return
        if (close.refusedTotal > 0) {
            attrs.add(Attribute(AppStateKeys.DROPPED_CHANGES, close.refusedTotal.toString()))
        }
        close.states.forEach { state ->
            val missing = (state.refused.toLong() + state.drops).coerceAtMost(Int.MAX_VALUE.toLong())
            if (missing > 0) {
                attrs.add(Attribute(AppStateKeys.DROPPED_COUNT + state.name, missing.toString()))
            }
            val final = state.finalValue
            if (state.refused > 0 && final != null) {
                attrs.add(Attribute(AppStateKeys.FINAL_VALUE + state.name, final.value))
                if (final.generated) {
                    attrs.add(Attribute(AppStateKeys.FINAL_VALUE_TYPE + state.name, AppStateKeys.SYSTEM))
                }
                state.finalSeq?.let { attrs.add(Attribute(AppStateKeys.FINAL_SEQ + state.name, it.toString())) }
            }
        }
    }

    private fun eventOf(change: JournalRecord.Change): SpanEvent {
        val eventAttrs = ArrayList<Attribute>(3 + change.attributes.size)
        eventAttrs.add(Attribute(AppStateKeys.SEQ, change.seq.toString()))
        eventAttrs.add(Attribute(AppStateKeys.NEW_VALUE, change.value))
        if (change.generated) {
            eventAttrs.add(Attribute(AppStateKeys.NEW_VALUE_TYPE, AppStateKeys.SYSTEM))
        }
        change.attributes.forEach { eventAttrs.add(Attribute(it.key, it.value)) }
        return SpanEvent(
            name = AppStateKeys.CHANGE_LOG_EVENT_PREFIX + change.name,
            timestampNanos = TimeUnit.MILLISECONDS.toNanos(change.timeMs),
            attributes = eventAttrs,
        )
    }

    /**
     * Computes the stamp for a native crash log from [journal]: the newest listed value of each state and the names of
     * states that may be stale.
     */
    fun deadProcessStamp(journal: StateJournal): Pair<StateSnapshot, List<String>> {
        val names = ArrayList<String>()
        val values = ArrayList<String>()
        val generated = ArrayList<Boolean>()
        fun put(name: String, value: String, isGenerated: Boolean) {
            val i = names.indexOf(name)
            if (i < 0) {
                names.add(name)
                values.add(value)
                generated.add(isGenerated)
            } else {
                values[i] = value
                generated[i] = isGenerated
            }
        }
        journal.open.values.forEach { put(it.name, it.value, it.generated) }
        journal.changes.forEach { put(it.name, it.value, it.generated) }
        val snapshot = StateSnapshot.of(journal.highestSeq, names, values, generated)

        val stale = when {
            journal.stopped || journal.limits.any { it.stateName == null } -> names.toList()
            else -> journal.limits.mapNotNull { it.stateName }.filter { it in names }.distinct()
        }
        return snapshot to stale
    }

    private fun List<Attribute>.valueOf(key: String): String? = firstOrNull { it.key == key }?.data

    private fun ByteArray.hex(offset: Int, length: Int): String {
        val sb = StringBuilder(length * 2)
        for (i in offset until offset + length) {
            val b = this[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4])
            sb.append(HEX[b and 0x0F])
        }
        return sb.toString()
    }

    private val ID_KEYS = listOf(
        EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
        EmbSessionAttributes.EMB_SESSION_PART_ID,
        EmbSessionAttributes.EMB_USER_SESSION_ID,
    )

    private const val TRACE_ID_BYTES = 16
    private const val SPAN_ID_BYTES = 8
    private const val HEX = "0123456789abcdef"
}
