package io.embrace.android.embracesdk.internal.state.journal

/**
 * One session part's journal, as the recorder sees it. Records are handed over under the recorder's lock, so a hand-over only
 * queues the record and never throws.
 */
interface StateJournal {
    fun handOver(record: StateJournalRecord): HandOverResult
}
