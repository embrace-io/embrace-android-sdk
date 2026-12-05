package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * What reading a session part's journal gave.
 */
sealed class StateJournalReadResult {

    /**
     * There is no journal: no file, or one a process left before it finished the journal's first record.
     */
    object NoJournal : StateJournalReadResult()

    /**
     * A journal exists but is unusable, so the part has no record of its changes.
     */
    object Unusable : StateJournalReadResult()

    /**
     * @param readFailed whether the read failed part way, so that the contents end before the journal does
     */
    class Read(val contents: StateJournalContents, val readFailed: Boolean) : StateJournalReadResult()
}
