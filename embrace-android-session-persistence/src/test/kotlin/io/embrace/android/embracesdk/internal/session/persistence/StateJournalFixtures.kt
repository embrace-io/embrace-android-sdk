package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateCloseEntry
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import okio.Buffer

internal const val JOURNAL_TIME_MS = 1_700_000_000_000L

internal fun openingRecord(
    seq: Long = 5,
    counts: Map<String, Int> = mapOf("network" to 3),
): StateJournalRecord.Opening = StateJournalRecord.Opening(
    snapshot = StateSnapshot.of(
        seq,
        listOf("network" to StateValue("wifi"), "screen" to StateValue("home", generated = true)),
    ),
    partStartTimeMs = JOURNAL_TIME_MS,
    notInSessionCounts = counts,
)

internal fun changeRecord(
    seq: Long,
    name: String = "network",
    value: String = "cell",
    generated: Boolean = false,
    attributes: Map<String, String> = emptyMap(),
): StateJournalRecord.Change = StateJournalRecord.Change(
    seq = seq,
    timeMs = JOURNAL_TIME_MS + seq,
    name = name,
    value = StateValue(value, generated),
    attributes = attributes,
)

internal fun closeRecord(lastSeq: Long = 20): StateJournalRecord.Close = StateJournalRecord.Close(
    lastSeq = lastSeq,
    refusedChanges = 7,
    globalLimit = 10_000,
    states = listOf(
        StateCloseEntry(
            name = "network",
            refused = 4,
            reportedDrops = 2,
            ownLimit = 100,
            finalValue = StateValue("wifi", generated = true),
            lastSeqInPart = 19,
        ),
    ),
)

/** The bytes of a journal holding [records]: the version header, then one framed entry for each. */
internal fun journalBytes(
    records: List<StateJournalRecord>,
    header: ByteArray = STATE_JOURNAL_VERSION_HEADER,
): ByteArray = Buffer().apply {
    write(header)
    records.forEach { write(it.toEntryBytes()) }
}.readByteArray()

/** Every field of [record] as text, so records can be compared though they hold no equality of their own. */
internal fun describe(record: StateJournalRecord): String = when (record) {
    is StateJournalRecord.Opening ->
        "opening seq=${record.snapshot.seq} start=${record.partStartTimeMs} " +
            "values=${List(record.snapshot.size) { "${record.snapshot.name(it)}:${record.snapshot.value(it)}" }} " +
            "counts=${record.notInSessionCounts}"
    is StateJournalRecord.Change ->
        "change seq=${record.seq} time=${record.timeMs} ${record.name}=${record.value} attrs=${record.attributes}"
    is StateJournalRecord.LimitReached ->
        "limit name=${record.stateName} limit=${record.limit} seq=${record.refusedSeq} time=${record.refusedTimeMs}"
    is StateJournalRecord.Close ->
        "close last=${record.lastSeq} refused=${record.refusedChanges} global=${record.globalLimit} " +
            record.states.joinToString { with(it) { "[$name $refused $reportedDrops $ownLimit $finalValue $lastSeqInPart]" } }
    StateJournalRecord.Stop -> "stop"
}

internal fun describe(read: StateJournalRead): List<String> = when (read) {
    StateJournalRead.Absent -> listOf("absent")
    is StateJournalRead.Unread -> listOf("unread ${read.reason}")
    is StateJournalRead.Read -> with(read.contents) {
        listOf(describe(opening)) + changes.map(::describe) + limits.map(::describe) +
            listOfNotNull(close?.let(::describe)) + "stopped=$stopped corrupt=${read.corruption != null}"
    }
}
