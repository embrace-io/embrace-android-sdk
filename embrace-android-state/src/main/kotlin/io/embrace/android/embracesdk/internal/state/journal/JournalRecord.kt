package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * An entry in a session part's state journal.
 */
sealed class JournalRecord

/**
 * The first record of every journal: where the sequence stood when the part began and every state's value then.
 *
 * @param seq the number of the last change made before the part began, 0 when no state had a value yet
 * @param notInSession changes of each state made while no journal was open, since the previous journal closed
 */
class OpenRecord(
    val seq: Long,
    val partStartMs: Long,
    val values: List<Pair<String, StateValue>>,
    val notInSession: List<Pair<String, Int>>,
) : JournalRecord()

/**
 * One change listed in the journal.
 *
 * @param timeMs the time its reporter gave
 */
class ChangeRecord(
    val seq: Long,
    val timeMs: Long,
    val name: String,
    val value: StateValue,
    val attributes: List<Pair<String, String>>,
) : JournalRecord()

/**
 * Written the first time in a part that a limit refuses a change. [name] is null for the limit across every state.
 */
class LimitRecord(
    val name: String?,
    val limit: Int,
    val seq: Long,
    val timeMs: Long,
) : JournalRecord()

/**
 * Written as the part's journal closes.
 *
 * @param lastSeq the number of the last change made in the process when the journal closed
 * @param refusedTotal how many changes a limit refused in the part, every state together
 * @param globalLimit the limit across states, present only when it refused a change
 */
class CloseRecord(
    val lastSeq: Long,
    val refusedTotal: Int,
    val states: List<ClosedState>,
    val globalLimit: Int?,
) : JournalRecord()

/**
 * What a closing journal says of one state that a limit refused a change of, or whose instrumentation reported drops.
 */
class ClosedState(
    val name: String,
    val refused: Int,
    val dropped: Int,
    val ownLimit: Int?,
    val finalValue: StateValue?,
    val finalSeq: Long?,
)

/**
 * Says the writer gave up on this journal. Nothing follows it.
 */
object StopRecord : JournalRecord()
