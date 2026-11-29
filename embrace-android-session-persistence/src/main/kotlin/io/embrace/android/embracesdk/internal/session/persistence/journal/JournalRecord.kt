package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * One entry of a session part's state journal. A journal holds an [Open], the part's [Change]s (with a [LimitReached]
 * ahead of the first change refused by each limit), and finally a [Close] if the part ended in the same process, or a
 * [Stop] if the writer gave up.
 */
sealed class JournalRecord {

    /**
     * Initial content of a part: every state's value as of change [initialSeq], the part's start time, and per-state counts
     * of changes made outside any session part since the previous journal ended (or since process start).
     */
    class Open(
        val startTimeMs: Long,
        val initialSeq: Long,
        val values: List<JournalValue>,
        val notInSessionCounts: List<JournalCount>,
    ) : JournalRecord()

    /**
     * A single state change with sequence number [seq] and the timestamp supplied by the reporter.
     */
    class Change(
        val seq: Long,
        val timeMs: Long,
        val name: String,
        val value: String,
        val generated: Boolean,
        val attributes: List<JournalAttribute>,
    ) : JournalRecord()

    /**
     * The first change in the part a limit refused: a state's own limit when [stateName] is set, otherwise the global one.
     */
    class LimitReached(
        val stateName: String?,
        val limit: Int,
        val seq: Long,
        val timeMs: Long,
    ) : JournalRecord()

    /**
     * What the part closed with.
     */
    class Close(
        val lastSeq: Long,
        val refusedTotal: Int,
        val globalLimit: Int?,
        val states: List<ClosedState>,
    ) : JournalRecord()

    /**
     * Written when the writer gives up on this journal.
     */
    object Stop : JournalRecord()
}

class JournalValue(val name: String, val value: String, val generated: Boolean)

class JournalCount(val name: String, val count: Int)

class JournalAttribute(val key: String, val value: String)

/**
 * Per-state summary written at close, for states that hit a limit or reported dropped changes.
 */
class ClosedState(
    val name: String,
    val refused: Int,
    val drops: Int,
    val ownLimit: Int?,
    val finalValue: JournalValue?,
    val finalSeq: Long?,
)
