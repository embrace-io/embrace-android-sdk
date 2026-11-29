package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateJournalContents

/**
 * What reading a session part's state journal came to.
 */
sealed class StateJournalRead {

    /**
     * The part holds no journal, as a part recorded without one does, or holds one that its process died too early to
     * begin.
     */
    object Absent : StateJournalRead()

    /**
     * The journal's format version is unsupported or its opening record is missing, so nothing is taken from it.
     */
    class Unread(val reason: String) : StateJournalRead()

    /**
     * What the journal holds up to the first record that could not be read. [corruption] is set where a record that was
     * all there did not decode or could not be followed.
     */
    class Read(val contents: StateJournalContents, val corruption: Throwable?) : StateJournalRead()
}
