package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.NamedStateCount
import io.embrace.android.embracesdk.internal.state.NamedStateValue
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateTally
import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * Version of the journal's own layout, kept apart from [FORMAT_VERSION] so that a change to one does not make the other
 * unreadable.
 */
internal const val STATE_JOURNAL_FORMAT_VERSION = 1

/**
 * The oldest journal layout this SDK still reads.
 */
internal const val STATE_JOURNAL_OLDEST_READABLE_VERSION = 1

internal const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"

/** Field numbers of the frames a journal file holds, which is read one frame at a time. */
internal const val STATE_JOURNAL_VERSION_TAG = 1

internal const val STATE_JOURNAL_ENTRY_TAG = 2

/** The frame a journal opens with, stamping the layout its entries are written in. */
internal val STATE_JOURNAL_VERSION_HEADER: ByteArray =
    StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = STATE_JOURNAL_FORMAT_VERSION))

/** The frame that marks a journal its writer gave up on. */
internal val STATE_JOURNAL_STOP_FRAME: ByteArray = frameOf(StateJournalEntryProto(stop = StateStopProto()))

internal fun frameOf(entry: StateJournalEntryProto): ByteArray =
    StateJournalProto.ADAPTER.encode(StateJournalProto(entries = listOf(entry)))

internal fun StateJournalRecord.toEntry(): StateJournalEntryProto = when (this) {
    is StateJournalRecord.Opening -> StateJournalEntryProto(
        opening = StateOpeningProto(
            sequence = sequence,
            start_time_ms = startTimeMs,
            values = values.map { StateValueProto(it.name, it.value.text, it.value.generated) },
            not_in_session_counts = notInSessionCounts.map { StateCountProto(it.name, it.count) },
        ),
    )

    is StateJournalRecord.Change -> StateJournalEntryProto(
        change = StateChangeProto(
            sequence = sequence,
            time_ms = timeMs,
            name = name,
            value_ = value.text,
            generated = value.generated,
            attributes = attributes.map { AttributeProto(it.key, it.value) },
        ),
    )

    is StateJournalRecord.LimitReached -> StateJournalEntryProto(
        limit_reached = StateLimitReachedProto(name = name, limit = limit, sequence = sequence, time_ms = timeMs),
    )

    is StateJournalRecord.Close -> StateJournalEntryProto(
        close = StateCloseProto(
            last_sequence = lastSequence,
            refused_changes = refusedChanges,
            states = states.map {
                StateTallyProto(
                    name = it.name,
                    refused_changes = it.refusedChanges,
                    reported_drops = it.reportedDrops,
                    limit = it.limit,
                    final_value = it.finalValue?.text,
                    final_value_generated = it.finalValue?.generated == true,
                    final_sequence = it.finalSequence,
                )
            },
            global_limit = globalLimit,
        ),
    )
}

internal fun StateOpeningProto.toRecord(): StateJournalRecord.Opening = StateJournalRecord.Opening(
    sequence = sequence,
    startTimeMs = start_time_ms,
    values = values.map { NamedStateValue(it.name, StateValue(it.value_, it.generated)) },
    notInSessionCounts = not_in_session_counts.map { NamedStateCount(it.name, it.count) },
)

internal fun StateChangeProto.toRecord(): StateJournalRecord.Change = StateJournalRecord.Change(
    sequence = sequence,
    timeMs = time_ms,
    name = name,
    value = StateValue(value_, generated),
    attributes = attributes.associateTo(LinkedHashMap()) { it.key to it.value_ },
)

internal fun StateLimitReachedProto.toRecord(): StateJournalRecord.LimitReached =
    StateJournalRecord.LimitReached(name = name, limit = limit, sequence = sequence, timeMs = time_ms)

internal fun StateCloseProto.toRecord(): StateJournalRecord.Close = StateJournalRecord.Close(
    lastSequence = last_sequence,
    refusedChanges = refused_changes,
    states = states.map {
        StateTally(
            name = it.name,
            refusedChanges = it.refused_changes,
            reportedDrops = it.reported_drops,
            limit = it.limit,
            finalValue = it.final_value?.let { text -> StateValue(text, it.final_value_generated) },
            finalSequence = it.final_sequence,
        )
    },
    globalLimit = global_limit,
)
