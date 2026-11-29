package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateClose
import io.embrace.android.embracesdk.internal.state.StateValue
import okio.Buffer

/**
 * The journal's format version, independent of the version of the part's other files. The SDK reads its own version and the
 * previous one, and skips a journal in any other version.
 */
internal const val STATE_JOURNAL_FORMAT_VERSION: Int = 1

internal const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"

/**
 * Encodes [record] for appending: its length as a varint, followed by the encoded record.
 */
internal fun encodeFramed(record: StateJournalRecord): ByteArray {
    val body = StateJournalRecord.ADAPTER.encode(record)
    val buffer = Buffer()
    var length = body.size
    while (length and 0x7F.inv() != 0) {
        buffer.writeByte((length and 0x7F) or 0x80)
        length = length ushr 7
    }
    buffer.writeByte(length)
    buffer.write(body)
    return buffer.readByteArray()
}

internal val headerRecord: StateJournalRecord =
    StateJournalRecord(header_ = StateJournalHeader(format_version = STATE_JOURNAL_FORMAT_VERSION))

internal val stopRecord: StateJournalRecord = StateJournalRecord(stop = StateJournalStop())

internal fun JournalRecord.toProto(): StateJournalRecord = when (this) {
    is JournalRecord.Open -> StateJournalRecord(
        open_ = StateJournalOpen(
            seq = seq,
            start_ms = startMs,
            values = values.map { (name, value) -> value.toProto(name) },
            not_in_session = notInSessionCounts.map { (name, count) -> StateJournalCount(name, count) },
        ),
    )

    is JournalRecord.Change -> StateJournalRecord(
        change = StateJournalChange(
            seq = seq,
            time_ms = timeMs,
            value_ = value.toProto(name),
            attributes = attributes.map { (key, value) -> StateJournalAttribute(key, value) },
        ),
    )

    is JournalRecord.Limit -> StateJournalRecord(
        limit = StateJournalLimit(
            global = name == null,
            name = name ?: "",
            limit = limit,
            seq = seq,
            time_ms = timeMs,
        ),
    )

    is JournalRecord.Close -> StateJournalRecord(
        close = StateJournalClose(
            last_seq = lastSeq,
            dropped_changes = droppedChanges,
            states = states.map {
                StateJournalStateClose(
                    name = it.name,
                    count = it.count,
                    limit_reached = it.limit != null,
                    limit = it.limit ?: 0,
                    final_value = it.finalValue.toProto(it.name),
                    has_final_seq = it.finalSeq != null,
                    final_seq = it.finalSeq ?: 0,
                )
            },
            global_limit_reached = globalLimit != null,
            global_limit = globalLimit ?: 0,
        ),
    )

    JournalRecord.Stop -> stopRecord
}

/**
 * The model record held by [this], or `null` for the header, which is only framing.
 */
internal fun StateJournalRecord.toModel(): JournalRecord? {
    open_?.let { open ->
        return JournalRecord.Open(
            seq = open.seq,
            startMs = open.start_ms,
            values = open.values.map { it.name to it.toModel() },
            notInSessionCounts = open.not_in_session.associate { it.name to it.count },
        )
    }
    change?.let { change ->
        val value = change.value_ ?: return null
        return JournalRecord.Change(
            seq = change.seq,
            timeMs = change.time_ms,
            name = value.name,
            value = value.toModel(),
            attributes = change.attributes.associate { it.key to it.value_ },
        )
    }
    limit?.let { limit ->
        return JournalRecord.Limit(
            name = if (limit.global) null else limit.name,
            limit = limit.limit,
            seq = limit.seq,
            timeMs = limit.time_ms,
        )
    }
    close?.let { close ->
        return JournalRecord.Close(
            lastSeq = close.last_seq,
            droppedChanges = close.dropped_changes,
            states = close.states.mapNotNull {
                StateClose(
                    name = it.name,
                    count = it.count,
                    limit = if (it.limit_reached) it.limit else null,
                    finalValue = it.final_value?.toModel() ?: return@mapNotNull null,
                    finalSeq = if (it.has_final_seq) it.final_seq else null,
                )
            },
            globalLimit = if (close.global_limit_reached) close.global_limit else null,
        )
    }
    if (stop != null) {
        return JournalRecord.Stop
    }
    return null
}

private fun StateValue.toProto(name: String): StateJournalValue = StateJournalValue(name = name, text = text, system = system)

private fun StateJournalValue.toModel(): StateValue = StateValue.of(text, system)
