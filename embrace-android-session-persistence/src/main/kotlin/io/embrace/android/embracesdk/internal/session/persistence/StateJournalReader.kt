package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateJournalContents
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import okio.BufferedSource
import java.io.IOException

internal const val UNSUPPORTED_STATE_JOURNAL_VERSION_MSG = "Unsupported format version in state journal"

internal const val STATE_JOURNAL_UNREADABLE_MSG = "State journal could not be read"

internal const val STATE_JOURNAL_OVER_LIMIT_MSG = "State journal holds more than its size limits allow"

internal const val STATE_JOURNAL_NO_OPENING_MSG = "State journal has no opening record"

/**
 * Decodes the state journal held in [source], one record at a time.
 *
 * Reading stops at the first unreadable record. A truncated trailing record, such as one left when the process was
 * killed mid-write, is expected and the earlier records are retained. The journal is also ended at that point, and flagged as stopped, by a
 * complete record that fails to decode, an oversized record, a change whose sequence number does not exceed its
 * predecessor's, or an explicit stop record. A file that ends before its first entry is complete reads as no journal.
 */
internal fun readStateJournal(
    source: BufferedSource,
    maxBytes: Long = MAX_PART_FILE_BYTES,
    maxRecordBytes: Long = MAX_RECORD_BYTES,
): StateJournalRead = StateJournalDecoder(SpanCollectionReader(source, maxBytes, maxRecordBytes)).read()

private class StateJournalDecoder(private val frames: SpanCollectionReader) {

    private var version: Int? = null
    private var opening: StateJournalRecord.Opening? = null
    private val changes = ArrayList<StateJournalRecord.Change>()
    private val limits = ArrayList<StateJournalRecord.LimitReached>()
    private var close: StateJournalRecord.Close? = null
    private var stopped = false
    private var lastSeq = 0L
    private var corruption: Throwable? = null
    private var unread: String? = null
    private var sawEntry = false

    fun read(): StateJournalRead {
        var reading = true
        while (reading) {
            reading = readFrame()
        }
        unread?.let { return StateJournalRead.Unread(it) }
        val overLimit = if (frames.stoppedAtLimit) IOException(STATE_JOURNAL_OVER_LIMIT_MSG) else null
        val failure = corruption ?: frames.corruption ?: overLimit
        val opened = opening
        if (opened == null) {
            // a file that ends before its first entry is whole is what a process leaves when it dies as the journal begins
            return if (sawEntry || failure != null) {
                StateJournalRead.Unread(STATE_JOURNAL_NO_OPENING_MSG)
            } else {
                StateJournalRead.Absent
            }
        }
        return StateJournalRead.Read(
            StateJournalContents(opened, changes, limits, close, stopped || failure != null),
            failure,
        )
    }

    private fun readFrame(): Boolean {
        val tag = frames.nextTag() ?: return false
        return when (tag) {
            STATE_JOURNAL_VERSION_TAG -> readVersion()
            STATE_JOURNAL_ENTRY_TAG -> readEntry()
            else -> frames.skipFrame()
        }
    }

    private fun readVersion(): Boolean {
        val read = frames.readVarint32() ?: return false
        if (version == null) {
            version = read
        }
        if (read !in READABLE_STATE_JOURNAL_VERSIONS) {
            unread = UNSUPPORTED_STATE_JOURNAL_VERSION_MSG
            return false
        }
        return true
    }

    private fun readEntry(): Boolean {
        if (version == null) {
            unread = UNSUPPORTED_STATE_JOURNAL_VERSION_MSG
            return false
        }
        val bytes = frames.readRecord() ?: return false
        sawEntry = true
        val entry = try {
            StateJournalEntryProto.ADAPTER.decode(bytes)
        } catch (exc: Exception) {
            corruption = exc
            return false
        }
        return take(entry)
    }

    /**
     * Keeps [entry], or returns false if the journal ends with it.
     */
    private fun take(entry: StateJournalEntryProto): Boolean {
        if (opening == null) {
            // anything before what a part opens with means the journal never began
            val first = entry.opening ?: return false
            opening = first.toRecord()
            lastSeq = first.seq
            return true
        }
        val change = entry.change
        val limit = entry.limit_reached
        val closing = entry.close
        return when {
            change != null -> takeChange(change)
            limit != null -> {
                limits.add(limit.toRecord())
                true
            }
            closing != null -> {
                close = closing.toRecord()
                false
            }
            else -> {
                // a record that says the writer stopped, a second opening, or an entry of no kind this SDK knows
                stopped = true
                false
            }
        }
    }

    private fun takeChange(change: StateChangeProto): Boolean {
        if (change.seq <= lastSeq) {
            stopped = true
            return false
        }
        lastSeq = change.seq
        changes.add(change.toRecord())
        return true
    }
}
