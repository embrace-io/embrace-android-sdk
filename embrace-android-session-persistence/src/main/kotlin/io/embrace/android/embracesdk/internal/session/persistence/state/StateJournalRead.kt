package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * What reading a session part's journal found.
 */
sealed class StateJournalRead {

    /** Nothing was ever started: no file, or no complete opening record. */
    object Absent : StateJournalRead()

    /** A journal is there but is unusable, such as a version this reader does not know. */
    object Unread : StateJournalRead()

    /** The journal can be used. */
    class Read(val contents: StateJournalContents) : StateJournalRead()
}
