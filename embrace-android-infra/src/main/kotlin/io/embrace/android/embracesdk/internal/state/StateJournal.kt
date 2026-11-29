package io.embrace.android.embracesdk.internal.state

/**
 * One session part's journal, as the recorder sees it: somewhere to hand records over to, in order, without waiting.
 */
interface StateJournal {

    /**
     * Queues [record] to be appended after every record queued before it, and returns at once. The recorder calls it while
     * holding its lock, so an implementation must do nothing here but insert into a queue.
     */
    fun append(record: StateJournalRecord)

    /**
     * How far the writing of this journal has got.
     */
    val progress: StateJournalProgress
}

/**
 * How far the one thread that writes a journal has got. It is written by that thread alone and read by any.
 */
class StateJournalProgress {

    /**
     * How many of the records handed over are on the device, counted in the order they were handed over.
     */
    @Volatile
    var appended: Int = 0

    /**
     * Whether the writer has stopped writing this journal, after which no record is appended to it but one that says so.
     */
    @Volatile
    var stopped: Boolean = false
}

/**
 * What was read back from a session part's journal.
 */
class StateJournalContents(
    val opening: StateJournalRecord.Opening,
    val changes: List<StateJournalRecord.Change>,
    val limits: List<StateJournalRecord.LimitReached>,

    /**
     * The close record, or null if the journal ends without one.
     */
    val close: StateJournalRecord.Close?,

    /**
     * Whether the journal itself shows that the writer gave up while the process was still alive: it ends with a stop
     * record, contains an undecodable record, or lists changes out of sequence order.
     */
    val stopped: Boolean,
) {

    /**
     * The highest sequence number in the journal: the last listed change, or a limit-rejected change if that number is
     * larger, or else the sequence number of the opening snapshot when no change is listed.
     */
    val highestSeq: Long
        get() {
            var highest = opening.snapshot.seq
            if (changes.isNotEmpty()) {
                highest = maxOf(highest, changes[changes.size - 1].seq)
            }
            for (limit in limits) {
                highest = maxOf(highest, limit.refusedSeq)
            }
            if (close != null) {
                highest = maxOf(highest, close.lastSeq)
            }
            return highest
        }
}
