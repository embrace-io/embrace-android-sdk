package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateEntry

/**
 * What the recorder hands a session part's journal. The writer adds a record of its own when it stops.
 */
sealed class StateJournalRecord {

    /**
     * What a part opens with: every value as of the last change before the part and that change's number, the part's start time,
     * and each state's count of changes made with no session part since the previous journal ended or the process started.
     */
    class Opening(
        val seq: Long,
        val startTimeMs: Long,
        val entries: List<StateEntry>,
        val notInSessionCounts: Map<String, Int>,
    ) : StateJournalRecord()

    /**
     * A change the part lists, with the time its reporter gave and the attributes its state declared.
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
     * The first change in a part that a limit refused: a state's own limit when [stateName] is not null, the global limit when
     * it is.
     */
    class Limit(
        val stateName: String?,
        val limit: Int,
        val seq: Long,
        val timeMs: Long,
    ) : StateJournalRecord()

    /**
     * What a part closes with.
     */
    class Close(
        val lastSeq: Long,
        val refusedTotal: Int,
        val states: List<ClosedState>,
        val globalLimit: Int?,
    ) : StateJournalRecord()

    /**
     * A state's counts as its part closes, for a state that had a change refused or drops reported. [ownLimit], [finalValue] and
     * [finalSeq] are present only for a state that had a change refused, [ownLimit] only when its own limit refused one.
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
