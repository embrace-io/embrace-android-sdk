package io.embrace.android.embracesdk.internal.session.persistence

/**
 * Outcome of reading a session part's `state_journal.pb` file.
 */
sealed class StateJournalReadResult {

    /**
     * File is missing, empty, version-only, or cut short inside its first record: no journal exists
     * and nothing is counted as unread.
     */
    object Absent : StateJournalReadResult()

    /**
     * File exists but cannot be used (unsupported version, missing version, first record not open,
     * undecodable first record, or read failure before/in the first record). Counted once per launch
     * as unread.
     */
    object Unusable : StateJournalReadResult()

    /**
     * Opening record and zero or more subsequent records were decoded. When [readErrorMidLaterRecord]
     * is true, a later read error or malformed frame stopped reading and should be counted once per
     * launch with unread journals.
     */
    data class Read(
        val journal: DecodedStateJournal,
        val readErrorMidLaterRecord: Boolean,
    ) : StateJournalReadResult()
}
