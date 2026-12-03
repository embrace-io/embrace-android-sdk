package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue

internal fun StateJournalRecord.toProto(): StateRecordProto = when (this) {
    is StateJournalRecord.Opening -> StateRecordProto(
        opening = StateOpeningProto(
            process_identifier = processIdentifier,
            sequence = sequence,
            part_start_time_ms = partStartTimeMs,
            values = values.map { it.toProto() },
            not_in_session_counts = notInSessionCounts.map { StateCountProto(name = it.name, count = it.count) },
        ),
    )
    is StateJournalRecord.Change -> StateRecordProto(
        change = StateChangeProto(
            sequence = sequence,
            timestamp_ms = timestampMs,
            name = name,
            value_ = value,
            generated = generated,
            attributes = attributes,
        ),
    )
    is StateJournalRecord.LimitReached -> StateRecordProto(
        limit = StateLimitProto(name = name, limit = limit, sequence = sequence, timestamp_ms = timestampMs),
    )
    is StateJournalRecord.Close -> StateRecordProto(
        close = StateCloseProto(
            sequence = sequence,
            refused_changes = refusedChanges,
            global_limit = globalLimit,
            tallies = tallies.map { it.toProto() },
        ),
    )
    StateJournalRecord.Stop -> StateRecordProto(stop = StateStopProto())
}

private fun StateValue.toProto(): StateValueProto = StateValueProto(name = name, value_ = value, generated = generated)

private fun StateTally.toProto(): StateTallyProto = StateTallyProto(
    name = name,
    refused_changes = refusedChanges,
    reported_drops = reportedDrops,
    change_limit = changeLimit,
    final_value = finalValue?.toProto(),
    final_sequence = finalSequence,
)
