package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * One record of a session part's journal of state changes.
 */
sealed class JournalRecord {

    /**
     * First record of a journal: the writing [processIdentifier] (empty if unknown), all values as of [seq] in first-value order,
     * [partStartMs], and per-state counts of changes that happened outside any part since the previous journal or process start.
     */
    class Opening(
        val processIdentifier: String,
        val seq: Long,
        val partStartMs: Long,
        val values: List<NamedValue>,
        val notInSessionCounts: List<NamedCount>,
    ) : JournalRecord()

    /**
     * A single state change: [seq], the caller-supplied [timestampMs], [name], [value] and [attributes] of the previous value.
     */
    class Change(
        val seq: Long,
        val timestampMs: Long,
        val name: String,
        val value: StateValue,
        val attributes: Map<String, String>,
    ) : JournalRecord()

    /**
     * Emitted when a limit first drops one of a part's changes; [name] is null for the global limit.
     */
    class Limit(
        val name: String?,
        val limit: Int,
        val refusedSeq: Long,
        val refusedTimestampMs: Long,
    ) : JournalRecord()

    /**
     * Final record of a journal: [lastSeq], the total refused by limits, a [StateClose] for each state with refusals or drops, and
     * [globalLimit] when that limit was hit.
     */
    class Close(
        val lastSeq: Long,
        val refusedTotal: Int,
        val states: List<StateClose>,
        val globalLimit: Int?,
    ) : JournalRecord()

    /**
     * Marks that the writer gave up on this journal; it is always the last record.
     */
    object Stop : JournalRecord()

    /**
     * A state's [value] under its [name].
     */
    class NamedValue(val name: String, val value: StateValue)

    /**
     * A [count] for the state [name].
     */
    class NamedCount(val name: String, val count: Int)

    /**
     * Per-state totals at close: [refused] and [dropped] counts, plus, when anything was refused, [ownLimit] (if the state's own limit
     * applied), [finalValue] and [finalSeq].
     */
    class StateClose(
        val name: String,
        val refused: Int,
        val dropped: Int,
        val ownLimit: Int?,
        val finalValue: StateValue?,
        val finalSeq: Long?,
    )
}
