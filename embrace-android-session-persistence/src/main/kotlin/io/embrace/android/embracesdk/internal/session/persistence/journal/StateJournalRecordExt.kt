package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.StateJournalAttribute
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChange
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalClose
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalCloseState
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalCount
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalEntry
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimit
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalOpen
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalStateValue
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalStop
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

internal fun StateJournalRecord.toEntry(): StateJournalEntry = when (this) {
    is StateJournalRecord.Open -> StateJournalEntry(
        part_open = StateJournalOpen(
            sequence = sequence,
            part_start_ms = partStartMs,
            values = List(snapshot.size) { index ->
                val value = snapshot.valueAt(index)
                StateJournalStateValue(name = snapshot.nameAt(index), text = value.text, generated = value.generated)
            },
            not_in_session = notInSessionCounts.map { StateJournalCount(name = it.name, count = it.count) },
        ),
    )

    is StateJournalRecord.Change -> StateJournalEntry(
        change = StateJournalChange(
            sequence = sequence,
            timestamp_ms = timestampMs,
            name = name,
            text = value.text,
            generated = value.generated,
            attributes = attributes.map { StateJournalAttribute(key = it.key, text = it.value) },
        ),
    )

    is StateJournalRecord.LimitReached -> StateJournalEntry(
        limit_reached = StateJournalLimit(name = name, limit = limit, sequence = sequence, timestamp_ms = timestampMs),
    )

    is StateJournalRecord.Close -> StateJournalEntry(
        part_close = StateJournalClose(
            last_sequence = lastSequence,
            refused_changes = refusedChanges,
            global_limit = globalLimit,
            states = states.map {
                StateJournalCloseState(
                    name = it.name,
                    refused_changes = it.refusedChanges,
                    reported_drops = it.reportedDrops,
                    limit = it.limit,
                    final_text = it.finalValue?.text,
                    final_generated = it.finalValue?.generated == true,
                    final_sequence = it.finalSequence,
                )
            },
        ),
    )

    is StateJournalRecord.Stop -> StateJournalEntry(stop = StateJournalStop())
}
