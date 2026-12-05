package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.session.persistence.AttributeProto
import io.embrace.android.embracesdk.internal.session.persistence.StateCountProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChangeProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalCloseProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimitProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalOpeningProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecordProto
import io.embrace.android.embracesdk.internal.session.persistence.StateTallyProto
import io.embrace.android.embracesdk.internal.session.persistence.StateValueProto
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * The record as one frame of the journal's file.
 */
internal fun StateJournalRecord.toFrame(): ByteArray = toProto().toFrame()

internal fun StateJournalRecordProto.toFrame(): ByteArray =
    StateJournalProto.ADAPTER.encode(StateJournalProto(records = listOf(this)))

private fun StateJournalRecord.toProto(): StateJournalRecordProto = when (this) {
    is StateJournalRecord.Opening -> StateJournalRecordProto(
        opening = StateJournalOpeningProto(
            process_identifier = processIdentifier,
            sequence = snapshot.sequence,
            part_start_ms = partStartMs,
            values = snapshot.toProtos(),
            not_in_session_counts = notInSessionCounts.map { StateCountProto(name = it.name, count = it.count) },
        ),
    )

    is StateJournalRecord.Change -> StateJournalRecordProto(
        change = StateJournalChangeProto(
            sequence = sequence,
            timestamp_ms = timestampMs,
            name = name,
            text = value.text,
            generated = value.generated,
            attributes = attributes.map { AttributeProto(key = it.key, value_ = it.value) },
        ),
    )

    is StateJournalRecord.Limit -> StateJournalRecordProto(
        limit = StateJournalLimitProto(
            name = name,
            limit = limit,
            sequence = sequence,
            timestamp_ms = timestampMs,
        ),
    )

    is StateJournalRecord.Close -> StateJournalRecordProto(
        close = StateJournalCloseProto(
            last_sequence = lastSequence,
            refused_changes = refusedChanges,
            global_limit = globalLimit,
            tallies = tallies.map { tally ->
                StateTallyProto(
                    name = tally.name,
                    refused_changes = tally.refusedChanges,
                    reported_drops = tally.reportedDrops,
                    own_limit = tally.ownLimit,
                    final_text = tally.finalValue?.text,
                    final_generated = tally.finalValue?.generated == true,
                    final_sequence = tally.finalSequence,
                )
            },
        ),
    )
}

private fun StateSnapshot.toProtos(): List<StateValueProto> = List(size) { index ->
    val value = valueAt(index)
    StateValueProto(name = keysAt(index).name, text = value.text, generated = value.generated)
}
