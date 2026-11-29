package io.embrace.android.embracesdk.internal.state

/**
 * An entry in a session part's journal, as handed over by the recorder. Each maps to its own record type in the file format.
 */
sealed class JournalRecord {

    /**
     * The first record of a part: every state's value as of the last change before the part, that change's sequence number, the part's
     * start time, and per state the number of changes made while no session part was open (since the previous journal ended or the
     * process started).
     */
    class Open(
        val seq: Long,
        val startMs: Long,
        val values: List<Pair<String, StateValue>>,
        val notInSessionCounts: Map<String, Int>,
    ) : JournalRecord()

    /**
     * A change recorded in the part: its sequence number, the time given by the reporter, the state's name, its new value, and its
     * attributes (limited to the keys the state declared).
     */
    class Change(
        val seq: Long,
        val timeMs: Long,
        val name: String,
        val value: StateValue,
        val attributes: Map<String, String>,
    ) : JournalRecord()

    /**
     * The first change in a part refused by a limit: [name] is the state whose limit was hit, or `null` for the global limit, along
     * with the limit's value and the refused change's sequence number and time. It counts toward neither limit.
     */
    class Limit(
        val name: String?,
        val limit: Int,
        val seq: Long,
        val timeMs: Long,
    ) : JournalRecord()

    /**
     * The last record of a part: the last sequence number, the count of changes refused by a limit, per-state counts, and the global
     * limit if it refused a change.
     */
    class Close(
        val lastSeq: Long,
        val droppedChanges: Int,
        val states: List<StateClose>,
        val globalLimit: Int?,
    ) : JournalRecord()

    /**
     * Written by the journal writer, not the recorder, when it stops writing this journal. Always the last record.
     */
    object Stop : JournalRecord()
}

/**
 * One state's entry in the closing record of a part.
 *
 * @param count changes refused by a limit plus transitions the instrumentation reported as dropped
 * @param limit the state's own limit, if it refused a change
 * @param finalValue the value when the part closed
 * @param finalSeq sequence number of the state's last change in the part, if it changed
 */
class StateClose(
    val name: String,
    val count: Int,
    val limit: Int?,
    val finalValue: StateValue,
    val finalSeq: Long?,
)

/**
 * A record handed to a journal. The writer sets [outcome] once it has appended or refused the record. The replay waits on it so that
 * no event reports a change the journal does not hold.
 */
class JournalTicket(val record: JournalRecord) {

    @Volatile
    var outcome: Int = PENDING

    companion object {
        const val PENDING: Int = 0
        const val APPENDED: Int = 1
        const val REFUSED: Int = 2
    }
}

/**
 * A session part's journal. [append] is called under the recorder's lock, so it must only queue.
 */
interface StateJournal {

    /**
     * True once the writer has stopped, after which only a stop record is written.
     */
    val stopped: Boolean

    fun append(record: JournalRecord): JournalTicket
}

/**
 * Called by the recorder under its lock. Calls only queue work. [onChange] returns false if an event was omitted.
 */
interface StateReplay {

    fun onPartOpen(ticket: JournalTicket, startMs: Long, snapshot: StateSnapshot)

    fun onChange(
        ticket: JournalTicket,
        change: JournalRecord.Change,
        previous: StateValue?,
        snapshot: StateSnapshot,
    ): Boolean
}
