package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateCloseEntry
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * Version of the state journal's own format, apart from [FORMAT_VERSION]. A journal of a version this SDK does not read
 * is left unread without costing the session part's other files.
 */
internal const val STATE_JOURNAL_FORMAT_VERSION = 1

/**
 * The journal versions this SDK reads: its own, and the one before it once there is one.
 */
internal val READABLE_STATE_JOURNAL_VERSIONS: IntRange = STATE_JOURNAL_FORMAT_VERSION..STATE_JOURNAL_FORMAT_VERSION

internal const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"

/** Field numbers of the records held in a state journal, which is read one record at a time. */
internal const val STATE_JOURNAL_VERSION_TAG = 1

internal const val STATE_JOURNAL_ENTRY_TAG = 2

/** The record a journal opens with, stamping the format its entries are written in. */
internal val STATE_JOURNAL_VERSION_HEADER: ByteArray =
    StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = STATE_JOURNAL_FORMAT_VERSION))

/** The bytes of the entry that says the writer stopped, which every journal keeps room for. */
internal val STATE_JOURNAL_STOP_ENTRY: ByteArray =
    StateJournalProto.ADAPTER.encode(StateJournalProto(entries = listOf(StateJournalEntryProto(stop = StateStopProto()))))

/** The bytes [record] costs once framed as one entry of a journal. */
internal fun StateJournalRecord.toEntryBytes(): ByteArray =
    StateJournalProto.ADAPTER.encode(StateJournalProto(entries = listOf(toEntry())))

internal fun StateJournalRecord.toEntry(): StateJournalEntryProto = when (this) {
    is StateJournalRecord.Opening -> StateJournalEntryProto(
        opening = StateOpeningProto(
            seq = snapshot.seq,
            start_time_ms = partStartTimeMs,
            values = List(snapshot.size) { index ->
                val value = snapshot.value(index)
                StateValueProto(name = snapshot.name(index), value_ = value.text, generated = value.generated)
            },
            not_in_session_counts = notInSessionCounts.map { StateCountProto(name = it.key, count = it.value) },
        ),
    )

    is StateJournalRecord.Change -> StateJournalEntryProto(
        change = StateChangeProto(
            seq = seq,
            time_ms = timeMs,
            name = name,
            value_ = value.text,
            generated = value.generated,
            attributes = attributes.map { StateAttributeProto(key = it.key, value_ = it.value) },
        ),
    )

    is StateJournalRecord.LimitReached -> StateJournalEntryProto(
        limit_reached = StateLimitReachedProto(
            name = stateName,
            limit = limit,
            refused_seq = refusedSeq,
            refused_time_ms = refusedTimeMs,
        ),
    )

    is StateJournalRecord.Close -> StateJournalEntryProto(
        close = StateCloseProto(
            last_seq = lastSeq,
            refused_changes = refusedChanges,
            global_limit = globalLimit,
            states = states.map {
                StateCloseEntryProto(
                    name = it.name,
                    refused = it.refused,
                    reported_drops = it.reportedDrops,
                    own_limit = it.ownLimit,
                    final_value = it.finalValue?.text,
                    final_generated = it.finalValue?.generated == true,
                    last_seq = it.lastSeqInPart,
                )
            },
        ),
    )

    StateJournalRecord.Stop -> StateJournalEntryProto(stop = StateStopProto())
}

internal fun StateOpeningProto.toRecord(): StateJournalRecord.Opening = StateJournalRecord.Opening(
    snapshot = StateSnapshot.of(seq, values.map { it.name to StateValue(it.value_, it.generated) }),
    partStartTimeMs = start_time_ms,
    notInSessionCounts = not_in_session_counts.associate { it.name to it.count },
)

internal fun StateChangeProto.toRecord(): StateJournalRecord.Change = StateJournalRecord.Change(
    seq = seq,
    timeMs = time_ms,
    name = name,
    value = StateValue(value_, generated),
    attributes = attributes.associate { it.key to it.value_ },
)

internal fun StateLimitReachedProto.toRecord(): StateJournalRecord.LimitReached = StateJournalRecord.LimitReached(
    stateName = name,
    limit = limit,
    refusedSeq = refused_seq,
    refusedTimeMs = refused_time_ms,
)

internal fun StateCloseProto.toRecord(): StateJournalRecord.Close = StateJournalRecord.Close(
    lastSeq = last_seq,
    refusedChanges = refused_changes,
    globalLimit = global_limit,
    states = states.map {
        StateCloseEntry(
            name = it.name,
            refused = it.refused,
            reportedDrops = it.reported_drops,
            ownLimit = it.own_limit,
            finalValue = it.final_value?.let { text -> StateValue(text, it.final_generated) },
            lastSeqInPart = it.last_seq,
        )
    },
)
