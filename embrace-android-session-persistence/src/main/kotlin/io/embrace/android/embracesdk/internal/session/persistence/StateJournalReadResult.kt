package io.embrace.android.embracesdk.internal.session.persistence

/**
 * Outcome of reading a session part's `state_journal.pb` file.
 */
sealed class StateJournalReadResult {

    /**
     * Returned when no `state_journal.pb` file exists or reading terminates with
     * [ProtoFrame.EndOfStream] or [ProtoFrame.Truncated] before a complete opening record is read.
     */
    object Absent : StateJournalReadResult()

    /**
     * Returned when a file is present with an unsupported or missing version header, a non-opening
     * first record, an undecodable first record, or an I/O error before the opening record finishes.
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
