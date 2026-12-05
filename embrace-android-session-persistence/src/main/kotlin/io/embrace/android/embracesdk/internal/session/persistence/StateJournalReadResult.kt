package io.embrace.android.embracesdk.internal.session.persistence

/**
 * Outcome of reading a session part's `state_journal.pb` file.
 */
sealed class StateJournalReadResult {

    /**
     * Returned when no `state_journal.pb` file exists, the file is empty, reading terminates
     * mid-varint inside the version header, or reading terminates with [ProtoFrame.EndOfStream] or
     * [ProtoFrame.TornTail] after a valid version header before a complete opening record is read.
     */
    object Absent : StateJournalReadResult()

    /**
     * Returned when a file begins with bytes that are not a supported version header or its start,
     * has a non-opening or undecodable first record, or fails with an I/O error before the opening
     * record finishes.
     */
    object Unusable : StateJournalReadResult()

    /**
     * Returned once an opening record has been decoded, together with all valid subsequent records.
     * [readErrorMidLaterRecord] is true if a later frame failed with a malformed wire format or I/O
     * exception.
     */
    data class Read(
        val journal: DecodedStateJournal,
        val readErrorMidLaterRecord: Boolean,
    ) : StateJournalReadResult()
}
