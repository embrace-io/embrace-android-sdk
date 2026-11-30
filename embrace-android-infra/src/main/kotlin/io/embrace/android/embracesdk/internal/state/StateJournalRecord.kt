package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.atomic.AtomicBoolean

/**
 * A state's name with a value of it.
 */
class NamedStateValue(val name: String, val value: StateValue)

/**
 * A state's name with a count that belongs to it.
 */
class NamedStateCount(val name: String, val count: Int)

/**
 * An entry in the journal kept for one session part. Entries are handed to the journal in the order they are created, and that
 * order is the order of the sequence numbers they carry.
 */
sealed class StateJournalRecord {

    /**
     * The first entry: where every state stood as the session part began.
     */
    class Opening(
        /**
         * Sequence number in force when the part started. Zero means no state had been set yet.
         */
        val sequence: Long,
        val startTimeMs: Long,
        val values: List<NamedStateValue>,

        /**
         * For each state that changed while no journal was open, how many times it did since the previous journal.
         */
        val notInSessionCounts: List<NamedStateCount>,
    ) : StateJournalRecord()

    /**
     * One change of one state.
     */
    class Change(
        val sequence: Long,
        val timeMs: Long,
        val name: String,
        val value: StateValue,
        val attributes: Map<String, String>,
    ) : StateJournalRecord()

    /**
     * Written once per limit and part, for the first change the limit rejects. A null [name] means the cross-state limit.
     */
    class LimitReached(
        val name: String?,
        val limit: Int,
        val sequence: Long,
        val timeMs: Long,
    ) : StateJournalRecord()

    /**
     * The last entry of a journal that was ended in the process that began it.
     */
    class Close(
        /**
         * Sequence number in force when the journal was closed.
         */
        val lastSequence: Long,

        /**
         * Total of numbered changes in this part that limits rejected.
         */
        val refusedChanges: Int,
        val states: List<StateTally>,

        /**
         * The limit shared by all states, if it kept a change out of the journal.
         */
        val globalLimit: Int?,
    ) : StateJournalRecord()
}

/**
 * What a journal's last entry says about one state that lost changes during the part.
 */
class StateTally(
    val name: String,

    /**
     * Count of this state's changes rejected by a limit.
     */
    val refusedChanges: Int,

    /**
     * Changes of the state that its instrumentation said it never reported.
     */
    val reportedDrops: Int,

    /**
     * This state's per-part limit, when that limit rejected something.
     */
    val limit: Int?,

    /**
     * The state's value as the journal ended, present if a limit kept one of its changes out.
     */
    val finalValue: StateValue?,

    /**
     * Sequence number of this state's final change in the part. Only set when a limit rejected one of its changes.
     */
    val finalSequence: Long?,
)

/**
 * How far the writing of one journal has got. The journal's writer updates it from its own thread, and whatever depends on an
 * entry being on disk reads it.
 */
class StateJournalProgress {

    /**
     * The ordinal of the last entry known to be on disk, or -1 if none is yet.
     */
    @Volatile
    var writtenOrdinal: Int = -1

    private val stop = AtomicBoolean(false)

    /**
     * Whether the journal can no longer be written to. Entries past [writtenOrdinal] will then never be on disk.
     */
    val stopped: Boolean get() = stop.get()

    /**
     * Marks the journal as one that can no longer be written to. Returns true for the one call that does so first.
     */
    fun markStopped(): Boolean = stop.compareAndSet(false, true)
}

/**
 * Takes the entries of one session part's journal. An implementation queues the entry for a worker and returns, without
 * touching the disk on the calling thread.
 */
interface StateJournalSink {

    val progress: StateJournalProgress

    /**
     * Queues [record], the entry numbered [ordinal] within this journal counting from 0.
     */
    fun append(ordinal: Int, record: StateJournalRecord)
}

/**
 * Told about what is listed in a journal so that it can be passed on to an app's own log receivers. The calls that name an
 * entry are made while the recorder's lock is held, so an implementation may only queue what it is given.
 */
interface StateReplaySink {

    /**
     * A journal could not take an entry and will take no more. Called with no lock held.
     */
    fun onJournalStopped() {}

    /**
     * A journal was begun for a session part that started at [startTimeMs], with the entry numbered [ordinal].
     */
    fun onJournalOpened(progress: StateJournalProgress, ordinal: Int, startTimeMs: Long, snapshot: StateSnapshot)

    /**
     * [change] was handed to a journal as the entry numbered [ordinal]. [snapshot] is what the change produced, and [previous]
     * is the outgoing value, absent for a state's very first one.
     */
    fun onChangeListed(
        progress: StateJournalProgress,
        ordinal: Int,
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateValue?,
    )
}
