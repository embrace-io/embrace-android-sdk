package io.embrace.android.embracesdk.internal.state

/**
 * One entry of a session part's state journal, in the order the recorder made them.
 */
sealed class StateJournalRecord {

    /**
     * The first record of a part's journal: a snapshot of all state values just before the part, the part's start time,
     * and per state, how many changes were recorded between the previous journal and this one when no part was open.
     */
    class Opening(
        val snapshot: StateSnapshot,
        val partStartTimeMs: Long,
        val notInSessionCounts: Map<String, Int>,
    ) : StateJournalRecord()

    /**
     * A change recorded during the part: its sequence number, the timestamp supplied by the reporter, and the attributes
     * retained with it.
     */
    class Change(
        val seq: Long,
        val timeMs: Long,
        val name: String,
        val value: StateValue,
        val attributes: Map<String, String>,
    ) : StateJournalRecord()

    /**
     * Written when a limit first rejects a change in the part: the state that owns the limit (null for the limit shared
     * by all states), the limit's value, and the sequence number and time of the rejected change.
     */
    class LimitReached(
        val stateName: String?,
        val limit: Int,
        val refusedSeq: Long,
        val refusedTimeMs: Long,
    ) : StateJournalRecord()

    /**
     * The final record of a part, written only if the part finishes in the same process that began it.
     */
    class Close(
        val lastSeq: Long,
        val refusedChanges: Int,
        val globalLimit: Int?,
        val states: List<StateCloseEntry>,
    ) : StateJournalRecord()

    /**
     * Marks that the writer abandoned this journal. Always the final record.
     */
    object Stop : StateJournalRecord()
}

/**
 * The close record's entry for one state that had changes missing from the journal.
 */
class StateCloseEntry(
    val name: String,

    /**
     * Changes that were assigned a sequence number but rejected by a limit, and so are not in the journal.
     */
    val refused: Int,

    /**
     * Changes the state's instrumentation reported as discarded before submission; these got no sequence number.
     */
    val reportedDrops: Int,

    /**
     * The state's own change limit, set only if that limit caused a rejection.
     */
    val ownLimit: Int?,

    /**
     * Final value of the state when the part ended, with the sequence number of its latest change inside the part. Set
     * for states that had a rejected change.
     */
    val finalValue: StateValue?,
    val lastSeqInPart: Long,
)
