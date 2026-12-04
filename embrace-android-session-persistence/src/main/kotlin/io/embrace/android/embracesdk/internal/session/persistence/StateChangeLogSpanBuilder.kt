package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.StateValidation
import java.security.MessageDigest

/**
 * Builds the `emb-states` change log span for a session part from its [DecodedStateJournal] and
 * session part span. Deterministic: depends only on inputs, reading no clock or random source.
 */
object StateChangeLogSpanBuilder {

    private const val INVALID_PARENT_SPAN_ID: String = "0000000000000000"
    private const val ATTR_PROCESS_IDENTIFIER: String = "emb.process_identifier"
    private const val ATTR_SESSION_PART_ID: String = "emb.session_part_id"
    private const val ATTR_USER_SESSION_ID: String = "emb.user_session_id"
    private const val ID_HASH_PREFIX: String = "states:"
    private const val TRACE_ID_BYTES: Int = 16
    private const val SPAN_ID_BYTES: Int = 8
    private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()

    /**
     * Builds the change log [Span], or returns null when [sessionPartSpan] lacks either a session
     * part ID or a start timestamp.
     */
    fun build(
        journal: DecodedStateJournal,
        sessionPartSpan: Span,
    ): Span? {
        val partId = sessionPartSpan.findAttr(ATTR_SESSION_PART_ID)?.takeIf { it.isNotEmpty() } ?: return null
        val startTimeNanos = sessionPartSpan.startTimeNanos ?: return null
        val endTimeNanos = sessionPartSpan.endTimeNanos ?: startTimeNanos

        val (traceId, spanId) = deriveIds(partId)
        val attributes = buildAttributes(journal, sessionPartSpan)
        val events = buildEvents(journal)

        return Span(
            traceId = traceId,
            spanId = spanId,
            parentSpanId = INVALID_PARENT_SPAN_ID,
            name = StateV2Constants.CHANGE_LOG_SPAN_NAME,
            startTimeNanos = startTimeNanos,
            endTimeNanos = endTimeNanos,
            status = if (journal.isTruncated) Span.Status.ERROR else Span.Status.UNSET,
            events = events,
            attributes = attributes,
            links = null,
        )
    }

    internal fun deriveIds(sessionPartId: String): Pair<String, String> {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$ID_HASH_PREFIX$sessionPartId".toByteArray(Charsets.UTF_8))
        val traceId = toLowerHex(digest, 0, TRACE_ID_BYTES)
        val spanId = toLowerHex(digest, TRACE_ID_BYTES, SPAN_ID_BYTES)
        return traceId to spanId
    }

    private fun buildAttributes(
        journal: DecodedStateJournal,
        sessionPartSpan: Span,
    ): List<Attribute> {
        val map = LinkedHashMap<String, String>()
        addBaseAttributes(map, journal, sessionPartSpan)
        addOpeningAttributes(map, journal)
        val close = journal.close
        if (close != null) {
            addCloseAttributes(map, close)
        } else {
            addLimitAttributes(map, journal)
        }
        return map.entries.map { (key, value) -> Attribute(key, value) }
    }

    private fun addBaseAttributes(
        map: MutableMap<String, String>,
        journal: DecodedStateJournal,
        sessionPartSpan: Span,
    ) {
        map[EmbType.State.key] = EmbType.State.value
        map[PrivateSpan.key] = PrivateSpan.value
        sessionPartSpan.findAttr(ATTR_PROCESS_IDENTIFIER)?.takeIf { it.isNotEmpty() }?.let {
            map[ATTR_PROCESS_IDENTIFIER] = it
        }
        sessionPartSpan.findAttr(ATTR_SESSION_PART_ID)?.let { map[ATTR_SESSION_PART_ID] = it }
        sessionPartSpan.findAttr(ATTR_USER_SESSION_ID)?.let { map[ATTR_USER_SESSION_ID] = it }
        if (journal.isTruncated) {
            map[ErrorCodeAttribute.Failure.key] = ErrorCodeAttribute.Failure.value
            map[StateV2Constants.ATTR_TRUNCATED] = "true"
        }
    }

    private fun addOpeningAttributes(
        map: MutableMap<String, String>,
        journal: DecodedStateJournal,
    ) {
        map[StateV2Constants.ATTR_INITIAL_SEQ] = journal.open.initialSeq.toString()
        for (entry in journal.open.initialValues) {
            map["${StateV2Constants.PREFIX_INITIAL_VALUE}${entry.name}"] = entry.value
            if (entry.isSystem) {
                map["${StateV2Constants.PREFIX_INITIAL_VALUE_TYPE}${entry.name}"] = StateV2Constants.VALUE_TYPE_SYSTEM
            }
        }
        for ((name, count) in journal.open.notInSessionCounts) {
            if (count > 0) {
                map["${StateV2Constants.PREFIX_NOT_IN_SESSION_COUNT}$name"] = count.toString()
            }
        }
    }

    private fun addLimitAttributes(
        map: MutableMap<String, String>,
        journal: DecodedStateJournal,
    ) {
        for (limit in journal.limits) {
            val key = if (limit.stateName != null) {
                "${StateV2Constants.PREFIX_CHANGE_LIMIT}${limit.stateName}"
            } else {
                StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT
            }
            if (!map.containsKey(key)) {
                map[key] = limit.limitValue.toString()
            }
        }
    }

    private fun addCloseAttributes(
        map: MutableMap<String, String>,
        close: io.embrace.android.embracesdk.internal.state.journal.JournalCloseData,
    ) {
        if (close.totalRefused > 0) {
            map[StateV2Constants.ATTR_DROPPED_CHANGES] = close.totalRefused.toString()
        }
        close.globalLimit?.let { globalLimit ->
            map[StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT] = globalLimit.toString()
        }
        for (summary in close.stateSummaries) {
            val dropped = StateValidation.saturatingAdd(summary.refusedCount, summary.reportedDropCount)
            if (dropped > 0) {
                map["${StateV2Constants.PREFIX_DROPPED_COUNT}${summary.name}"] = dropped.toString()
            }
            summary.stateLimit?.let { limit ->
                map["${StateV2Constants.PREFIX_CHANGE_LIMIT}${summary.name}"] = limit.toString()
            }
            val finalValue = summary.finalValue
            if (finalValue != null) {
                map["${StateV2Constants.PREFIX_FINAL_VALUE}${summary.name}"] = finalValue
                if (summary.finalIsSystem) {
                    map["${StateV2Constants.PREFIX_FINAL_VALUE_TYPE}${summary.name}"] = StateV2Constants.VALUE_TYPE_SYSTEM
                }
                summary.finalSeq?.let { finalSeq ->
                    map["${StateV2Constants.PREFIX_FINAL_SEQ}${summary.name}"] = finalSeq.toString()
                }
            }
        }
    }

    private fun buildEvents(journal: DecodedStateJournal): List<SpanEvent> =
        journal.changes.map { change ->
            val attrs = ArrayList<Attribute>(3 + change.attributes.size)
            attrs.add(Attribute(StateV2Constants.ATTR_SEQ, change.seq.toString()))
            attrs.add(Attribute(StateV2Constants.ATTR_NEW_VALUE, change.newValue))
            if (change.isSystem) {
                attrs.add(Attribute(StateV2Constants.ATTR_NEW_VALUE_TYPE, StateV2Constants.VALUE_TYPE_SYSTEM))
            }
            for ((key, value) in change.attributes) {
                attrs.add(Attribute(key, value))
            }
            SpanEvent(
                name = "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}${change.stateName}",
                timestampNanos = change.timestampMs.millisToNanos(),
                attributes = attrs,
            )
        }

    private fun Span.findAttr(key: String): String? =
        attributes?.firstOrNull { it.key == key }?.data

    private fun toLowerHex(bytes: ByteArray, offset: Int, length: Int): String {
        val chars = CharArray(length * 2)
        for (i in 0 until length) {
            val v = bytes[offset + i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}
