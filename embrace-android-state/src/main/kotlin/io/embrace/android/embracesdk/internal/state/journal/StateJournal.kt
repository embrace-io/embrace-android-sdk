package io.embrace.android.embracesdk.internal.state.journal

/**
 * One session part's journal, as the recorder sees it: somewhere to hand records, in order, without waiting for them
 * to be written.
 */
interface StateJournal {

    /**
     * Whether the journal has stopped taking records, after which its part is no longer journaled.
     */
    val stopped: Boolean

    /**
     * Hands [record] over to be written after every record handed over before it. Never throws.
     *
     * @return false if the record could not be handed over, which stops the journal
     */
    fun append(record: StateJournalRecord, settlement: RecordSettlement?): Boolean
}
