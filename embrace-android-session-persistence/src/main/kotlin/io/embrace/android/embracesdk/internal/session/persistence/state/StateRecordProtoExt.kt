package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.journal.StateChangeCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue

/**
 * The record this frame holds, or null if it holds none of the kinds this SDK knows.
 */
internal fun StateRecordProto.toRecord(): StateJournalRecord? = when {
    opening != null -> StateJournalRecord.Opening(
        processIdentifier = opening.process_identifier,
        sequence = opening.sequence,
        partStartTimeMs = opening.part_start_time_ms,
        values = opening.values.map { it.toValue() },
        notInSessionCounts = opening.not_in_session_counts.map { StateChangeCount(it.name, it.count) },
    )
    change != null -> StateJournalRecord.Change(
        sequence = change.sequence,
        timestampMs = change.timestamp_ms,
        name = change.name,
        value = change.value_,
        generated = change.generated,
        attributes = change.attributes,
    )
    limit != null -> StateJournalRecord.LimitReached(
        name = limit.name,
        limit = limit.limit,
        sequence = limit.sequence,
        timestampMs = limit.timestamp_ms,
    )
    close != null -> StateJournalRecord.Close(
        sequence = close.sequence,
        refusedChanges = close.refused_changes,
        globalLimit = close.global_limit,
        tallies = close.tallies.map { it.toTally() },
    )
    stop != null -> StateJournalRecord.Stop
    else -> null
}

private fun StateValueProto.toValue(): StateValue = StateValue(name = name, value = value_, generated = generated)

private fun StateTallyProto.toTally(): StateTally = StateTally(
    name = name,
    refusedChanges = refused_changes,
    reportedDrops = reported_drops,
    changeLimit = change_limit,
    finalValue = final_value?.toValue(),
    finalSequence = final_sequence,
)
