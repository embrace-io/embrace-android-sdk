package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateEntry

/**
 * What the recorder hands a session part's journal. The writer adds a record of its own when it stops.
 *
 * A record that nothing waits on is its own [StateJournalEntry], so handing one over allocates nothing more.
 */
sealed class StateJournalRecord : StateJournalEntry {

    override val record: StateJournalRecord
        get() = this

    override fun settle(written: Boolean) = Unit

    /**
     * First record of a part's journal: the identifier of the process writing it, the values and sequence number in force when the
     * part began, its start time, and per state how many changes happened outside any part since the last journal ended or the
     * process started.
     */
    class Opening(
        val processIdentifier: String,
        val seq: Long,
        val startTimeMs: Long,
        val entries: List<StateEntry>,
        val notInSessionCounts: Map<String, Int>,
    ) : StateJournalRecord()

    /**
     * One change in the part, with the reporter's timestamp and the attributes the state declared.
     */
    class Change(
        val seq: Long,
        val timeMs: Long,
        val name: String,
        val value: String,
        val generated: Boolean,
        val attributes: Map<String, String>,
    ) : StateJournalRecord()

    /**
     * Written when a limit first turned a change away in this part. [stateName] identifies the state whose own limit applied; it is
     * null for the global limit.
     */
    class Limit(
        val stateName: String?,
        val limit: Int,
        val seq: Long,
        val timeMs: Long,
    ) : StateJournalRecord()

    /**
     * Last record of a part's journal, with the final counts.
     */
    class Close(
        val lastSeq: Long,
        val refusedTotal: Int,
        val states: List<ClosedState>,
        val globalLimit: Int?,
    ) : StateJournalRecord()

    /**
     * A state's counts as its part closes, for a state with refused changes or reported drops. [ownLimit], [finalValue] and
     * [finalSeq] are set only when something was refused, and [ownLimit] only when the state's own limit refused it.
     */
    class ClosedState(
        val name: String,
        val refused: Int,
        val drops: Int,
        val ownLimit: Int?,
        val finalValue: StateEntry?,
        val finalSeq: Long?,
    )
}
