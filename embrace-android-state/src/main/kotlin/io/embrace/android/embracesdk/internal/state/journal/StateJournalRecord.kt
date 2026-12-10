package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * What the recorder hands a session part's journal to write.
 */
sealed class StateJournalRecord {

    /**
     * What a part's journal starts with, which makes the part readable without any other part.
     *
     * @param snapshot the values as they stood when the journal opened
     * @param notInSessionCounts for each state, its changes made with no journal open since the last one closed
     */
    data class Opening(
        val processIdentifier: String,
        val snapshot: StateSnapshot,
        val partStartMs: Long,
        val notInSessionCounts: List<StateCountEntry>,
    ) : StateJournalRecord()

    data class Change(
        val sequence: Long,
        val timestampMs: Long,
        val name: String,
        val value: StateValue,
        val attributes: Map<String, String>,
    ) : StateJournalRecord()

    /**
     * Written when a limit first keeps a change out of a part's journal.
     *
     * @param name the state whose own limit it was, or null for the limit across every state
     * @param sequence the number of the change that was kept out
     */
    data class Limit(
        val name: String?,
        val limit: Int,
        val sequence: Long,
        val timestampMs: Long,
    ) : StateJournalRecord()

    /**
     * What a part's journal ends with when the process that opened it closes it.
     *
     * @param globalLimit the limit across every state, if it kept a change out
     */
    data class Close(
        val lastSequence: Long,
        val refusedChanges: Int,
        val globalLimit: Int?,
        val tallies: List<StateTally>,
    ) : StateJournalRecord()
}
