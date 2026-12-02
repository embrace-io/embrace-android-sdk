package io.embrace.android.embracesdk.internal.state.journal

/**
 * Learns what a journal's writer has made durable, so what follows from a record waits until the record is written.
 */
interface StateAppendListener {

    /**
     * [record] and every record handed to [journal] before it were appended. Called on the writer's worker.
     */
    fun onAppended(journal: StateJournal, record: StateJournalRecord)

    /**
     * [journal] appends nothing more, so a record handed to it that was not reported appended never will be.
     */
    fun onStopped(journal: StateJournal)
}
