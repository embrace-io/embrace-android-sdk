package io.embrace.android.embracesdk.internal.state.journal

/**
 * One session part's journal, as the recorder sees it. Entries are handed over under the recorder's lock, so a hand-over only
 * queues the entry and never throws.
 */
interface StateJournal {

    /**
     * Whether the journal has stopped taking records. Read without a lock: a stop on the writer's worker can land just after a read.
     */
    val stopped: Boolean

    fun handOver(entry: StateJournalEntry): HandOverResult
}
