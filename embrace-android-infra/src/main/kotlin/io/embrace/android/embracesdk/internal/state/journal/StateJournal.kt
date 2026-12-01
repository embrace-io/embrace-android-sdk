package io.embrace.android.embracesdk.internal.state.journal

/**
 * Where the recorder hands the records of the part in progress.
 */
interface StateJournal {

    /**
     * Takes [record] for writing and returns whether it could be handed on. It must not throw and must not block.
     *
     * Returning false closes the journal to further offers. It does not by itself say that [record] was dropped: an
     * implementation that queues can find the record already taken off its queue by a drain that was ending. Callers read
     * [StateJournalRecord.isWritten], which is settled by the time this returns.
     */
    fun offer(record: StateJournalRecord): Boolean

    /**
     * Claims the one count this journal gets for having stopped before its part ended. True for the first caller only, so a
     * stop that several places notice, or that is noticed after the recorder has moved on to another journal, is still counted
     * exactly once.
     */
    fun claimStop(): Boolean
}
