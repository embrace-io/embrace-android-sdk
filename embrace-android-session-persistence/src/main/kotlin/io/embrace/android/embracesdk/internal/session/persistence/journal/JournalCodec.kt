package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.state.StateValue
import okio.ByteString
import java.io.IOException

/** The name of a session part's journal of state changes, in the part's folder. */
const val STATE_JOURNAL_FILE_NAME: String = "state_journal.pb"

/** Journal format version written by this SDK. Readers accept this version and its predecessor; 1 has no predecessor. */
internal const val JOURNAL_FORMAT_VERSION = 1

internal const val JOURNAL_VERSION_FIELD = 1
internal const val JOURNAL_RECORD_FIELD = 2

/**
 * Turns records into the frames the journal is made of, and frames back into records.
 */
internal class JournalCodec {

    /** The frame that starts a journal, holding its format version. */
    val versionFrame: ByteArray = StateJournalFile.ADAPTER.encode(StateJournalFile(format_version = JOURNAL_FORMAT_VERSION))

    /** Encoded stop record; its size is reserved under the file cap. */
    val stopFrame: ByteArray = recordFrame(JournalRecord.Stop)

    /** The frame that holds [record]. */
    fun recordFrame(record: JournalRecord): ByteArray =
        StateJournalFile.ADAPTER.encode(StateJournalFile(records = listOf(record.toProto())))

    /** The record a record frame's [body] holds, or a throw where it does not decode or holds no known kind. */
    fun decodeRecord(body: ByteString): JournalRecord {
        val proto = StateJournalRecordProto.ADAPTER.decode(body)
        return proto.opening?.toRecord()
            ?: proto.change?.toRecord()
            ?: proto.limit?.toRecord()
            ?: proto.close?.toRecord()
            ?: proto.stop?.let { JournalRecord.Stop }
            ?: throw IOException("Unrecognized journal record type")
    }
}

private fun JournalRecord.toProto(): StateJournalRecordProto = when (this) {
    is JournalRecord.Opening -> StateJournalRecordProto(
        opening = JournalOpeningProto(
            process_identifier = processIdentifier,
            seq = seq,
            part_start_ms = partStartMs,
            values = values.map { JournalValueProto(it.name, it.value.text, it.value.generated) },
            not_in_session_counts = notInSessionCounts.map { JournalCountProto(it.name, it.count) },
        ),
    )
    is JournalRecord.Change -> StateJournalRecordProto(
        change = JournalChangeProto(
            seq = seq,
            timestamp_ms = timestampMs,
            name = name,
            value_ = value.text,
            generated = value.generated,
            attributes = attributes.map { JournalAttributeProto(it.key, it.value) },
        ),
    )
    is JournalRecord.Limit -> StateJournalRecordProto(
        limit = JournalLimitProto(name = name, limit = limit, refused_seq = refusedSeq, refused_timestamp_ms = refusedTimestampMs),
    )
    is JournalRecord.Close -> StateJournalRecordProto(
        close = JournalCloseProto(
            last_seq = lastSeq,
            refused_total = refusedTotal,
            states = states.map {
                JournalStateCloseProto(
                    name = it.name,
                    refused = it.refused,
                    dropped = it.dropped,
                    own_limit = it.ownLimit,
                    final_value = it.finalValue?.let { value -> JournalValueProto(it.name, value.text, value.generated) },
                    final_seq = it.finalSeq,
                )
            },
            global_limit = globalLimit,
        ),
    )
    JournalRecord.Stop -> StateJournalRecordProto(stop = JournalStopProto())
}

private fun JournalOpeningProto.toRecord() = JournalRecord.Opening(
    processIdentifier = process_identifier,
    seq = seq,
    partStartMs = part_start_ms,
    values = values.map { JournalRecord.NamedValue(it.name, StateValue(it.value_, it.generated)) },
    notInSessionCounts = not_in_session_counts.map { JournalRecord.NamedCount(it.name, it.count) },
)

private fun JournalChangeProto.toRecord() = JournalRecord.Change(
    seq = seq,
    timestampMs = timestamp_ms,
    name = name,
    value = StateValue(value_, generated),
    attributes = attributes.associate { it.key to it.value_ },
)

private fun JournalLimitProto.toRecord() = JournalRecord.Limit(
    name = name,
    limit = limit,
    refusedSeq = refused_seq,
    refusedTimestampMs = refused_timestamp_ms,
)

private fun JournalCloseProto.toRecord() = JournalRecord.Close(
    lastSeq = last_seq,
    refusedTotal = refused_total,
    states = states.map {
        JournalRecord.StateClose(
            name = it.name,
            refused = it.refused,
            dropped = it.dropped,
            ownLimit = it.own_limit,
            finalValue = it.final_value?.let { value -> StateValue(value.value_, value.generated) },
            finalSeq = it.final_seq,
        )
    },
    globalLimit = global_limit,
)
