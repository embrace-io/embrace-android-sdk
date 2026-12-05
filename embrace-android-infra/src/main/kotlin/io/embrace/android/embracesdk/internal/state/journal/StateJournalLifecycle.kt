package io.embrace.android.embracesdk.internal.state.journal

/**
 * Drives session-part journal boundaries on the state recorder from the session part writer.
 */
interface StateJournalLifecycle {

    fun openJournal(sink: StateJournalSink, partStartTimeMs: Long)

    fun rotateJournal(nextSink: StateJournalSink, nextPartStartTimeMs: Long)

    fun closeJournal()
}
