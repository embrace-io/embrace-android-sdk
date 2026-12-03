package io.embrace.android.embracesdk.internal.state.journal

/**
 * Where the recorder hands the records of one session part. The recorder calls it while holding its lock, so an
 * implementation only queues the record: it never touches a file or throws.
 */
interface StateJournal {

    /**
     * Whether the journal has stopped taking records, because one could not be written or handed over. Nothing of the
     * part is recorded once it has.
     */
    val stopped: Boolean

    /**
     * Queues [record] to be written after every record handed over before it. [settlement] is told once the record is
     * written or given up.
     *
     * Returns false if the record could not be queued, in which case the journal has stopped.
     */
    fun handOver(record: StateJournalRecord, settlement: StateRecordSettlement?): Boolean
}
