package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

internal fun StateJournalRecord.toProto(): StateJournalRecordProto = when (this) {
    is StateJournalRecord.Opening -> StateJournalRecordProto(
        opening = StateJournalOpeningProto(
            process_identifier = processIdentifier,
            seq = seq,
            start_time_ms = startTimeMs,
            values = entries.map { it.toProto() },
            not_in_session_counts = notInSessionCounts.map { StateCountProto(name = it.key, count = it.value) },
        ),
    )
    is StateJournalRecord.Change -> StateJournalRecordProto(
        change = StateJournalChangeProto(
            seq = seq,
            time_ms = timeMs,
            name = name,
            value_ = value,
            generated = generated,
            attributes = attributes.map { StateAttributeProto(key = it.key, value_ = it.value) },
        ),
    )
    is StateJournalRecord.Limit -> StateJournalRecordProto(
        limit = StateJournalLimitProto(state_name = stateName, limit = limit, seq = seq, time_ms = timeMs),
    )
    is StateJournalRecord.Close -> StateJournalRecordProto(
        close = StateJournalCloseProto(
            last_seq = lastSeq,
            refused_total = refusedTotal,
            states = states.map { state ->
                StateJournalClosedStateProto(
                    name = state.name,
                    refused = state.refused,
                    drops = state.drops,
                    own_limit = state.ownLimit,
                    final_value = state.finalValue?.toProto(),
                    final_seq = state.finalSeq,
                )
            },
            global_limit = globalLimit,
        ),
    )
}

internal fun StateJournalOpeningProto.toRecord(): StateJournalRecord.Opening = StateJournalRecord.Opening(
    processIdentifier = process_identifier,
    seq = seq,
    startTimeMs = start_time_ms,
    entries = values.map { it.toEntry() },
    notInSessionCounts = not_in_session_counts.associateTo(LinkedHashMap()) { it.name to it.count },
)

internal fun StateJournalChangeProto.toRecord(): StateJournalRecord.Change = StateJournalRecord.Change(
    seq = seq,
    timeMs = time_ms,
    name = name,
    value = value_,
    generated = generated,
    attributes = attributes.associateTo(LinkedHashMap()) { it.key to it.value_ },
)

internal fun StateJournalLimitProto.toRecord(): StateJournalRecord.Limit =
    StateJournalRecord.Limit(stateName = state_name, limit = limit, seq = seq, timeMs = time_ms)

internal fun StateJournalCloseProto.toRecord(): StateJournalRecord.Close = StateJournalRecord.Close(
    lastSeq = last_seq,
    refusedTotal = refused_total,
    states = states.map { state ->
        StateJournalRecord.ClosedState(
            name = state.name,
            refused = state.refused,
            drops = state.drops,
            ownLimit = state.own_limit,
            finalValue = state.final_value?.toEntry(),
            finalSeq = state.final_seq,
        )
    },
    globalLimit = global_limit,
)

private fun StateEntry.toProto(): StateValueProto = StateValueProto(name = name, value_ = value, generated = generated)

private fun StateValueProto.toEntry(): StateEntry = StateEntry(name = name, value = value_, generated = generated)
