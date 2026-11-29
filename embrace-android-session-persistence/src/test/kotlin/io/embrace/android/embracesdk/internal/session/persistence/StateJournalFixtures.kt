package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateClose
import io.embrace.android.embracesdk.internal.state.StateValue
import java.io.File

internal fun journalOpen(
    seq: Long = 0,
    startMs: Long = 1_000,
    values: List<Pair<String, StateValue>> = emptyList(),
    notInSession: Map<String, Int> = emptyMap(),
) = JournalRecord.Open(seq, startMs, values, notInSession)

internal fun journalChange(
    seq: Long,
    name: String = "foreground",
    value: String = "v",
    timeMs: Long = 2_000,
    system: Boolean = false,
    attributes: Map<String, String> = emptyMap(),
) = JournalRecord.Change(seq, timeMs, name, StateValue.of(value, system), attributes)

internal fun journalClose(
    lastSeq: Long,
    droppedChanges: Int = 0,
    states: List<StateClose> = emptyList(),
    globalLimit: Int? = null,
) = JournalRecord.Close(lastSeq, droppedChanges, states, globalLimit)

internal fun stateClose(
    name: String,
    count: Int,
    finalValue: String,
    limit: Int? = null,
    finalSeq: Long? = null,
    system: Boolean = false,
) = StateClose(name, count, limit, StateValue.of(finalValue, system), finalSeq)

internal fun journalFileIn(partDir: File): File = File(partDir, STATE_JOURNAL_FILE_NAME)

/**
 * Writes [records] through the real writer, so the bytes match what a real part leaves behind.
 */
internal fun writeJournal(partDir: File, vararg records: JournalRecord) {
    val journal = StateJournalFile(partDir)
    records.forEach { check(journal.append(it)) }
    journal.close()
}

/**
 * The number of bytes a record occupies in the file when appended.
 */
internal fun framedSize(record: JournalRecord): Int = encodeFramed(record.toProto()).size
