package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * The outcome of reading a session part's state journal.
 */
sealed class StateJournalRead {

    /**
     * No usable content: the file is missing, or it was truncated before the first record was complete.
     */
    object NoJournal : StateJournalRead()

    /**
     * There is a journal and it cannot be used. [undecodable] is set if that is because its first record was all
     * there and could not be decoded.
     */
    class Unread(val undecodable: Throwable?) : StateJournalRead()

    /**
     * The journal was read, as far as it could be.
     */
    class Read(val journal: DecodedStateJournal) : StateJournalRead()
}
