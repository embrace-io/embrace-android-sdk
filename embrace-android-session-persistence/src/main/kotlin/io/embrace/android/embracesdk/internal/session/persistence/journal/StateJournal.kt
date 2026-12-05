package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * One session part's journal of state changes, as whatever records the changes sees it.
 */
interface StateJournal {

    /** Whether nothing more is appended for this part. */
    val stopped: Boolean

    /**
     * Hands [record] over to be appended, telling [settlement] once whether it was. Never throws. Returns false where it could not be
     * handed over.
     */
    fun offer(record: JournalRecord, settlement: JournalSettlement?): Boolean

    /**
     * Halts the journal without writing a stop record, leaving the file as a killed process would.
     */
    fun stopWithoutRecord()
}
