package io.embrace.android.embracesdk.internal.state.journal

/**
 * One entry of a session part's journal, as the recorder hands it over and as it is read back. How an entry is laid
 * out in the file belongs to whatever writes the file.
 */
sealed class StateJournalRecord {

    /**
     * First record of a journal: the writing process, the values of all states as of the most recent change
     * before the journal opened with that change's [sequence], when the part started, and for each state how many of
     * its changes happened outside any session part since the previous journal.
     */
    class Opening(
        val processIdentifier: String,
        val sequence: Long,
        val partStartTimeMs: Long,
        val values: List<StateValue>,
        val notInSessionCounts: List<StateChangeCount>,
    ) : StateJournalRecord()

    /**
     * A change the part lists. [attributes] hold only keys the state declared, as alternating keys and values.
     */
    class Change(
        val sequence: Long,
        val timestampMs: Long,
        val name: String,
        val value: String,
        val generated: Boolean,
        val attributes: List<String>,
    ) : StateJournalRecord()

    /**
     * Emitted once per limit per journal, when that limit first rejects a change. [name] is the state whose own
     * limit it was, or null for the limit across states. [sequence] and [timestampMs] are those of the change refused.
     */
    class LimitReached(
        val name: String?,
        val limit: Int,
        val sequence: Long,
        val timestampMs: Long,
    ) : StateJournalRecord()

    /**
     * Last record of a complete journal: the final sequence, the total of rejected changes, the limit
     * across states if it kept one out, and a [StateTally] for each state that has something the journal does not list.
     */
    class Close(
        val sequence: Long,
        val refusedChanges: Int,
        val globalLimit: Int?,
        val tallies: List<StateTally>,
    ) : StateJournalRecord()

    /**
     * Marker that the writer gave up on this journal in a live process. Only the writer creates it.
     */
    object Stop : StateJournalRecord()
}
