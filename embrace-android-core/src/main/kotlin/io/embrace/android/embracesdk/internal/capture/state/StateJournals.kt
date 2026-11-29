package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.session.persistence.journal.AppendCallback
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.state.StateSnapshot

/**
 * Lets the part writer start and finish a session part's journal. Calls run while the recorder holds its lock, so each
 * change is written to whichever journal is open at that moment.
 */
interface StateJournals {

    /**
     * Opens a journal for a session part that started at [partStartTimeMs], where none is open.
     */
    fun begin(sink: StateJournalSink, partStartTimeMs: Long)

    /**
     * Atomically closes the current journal and opens the next part's, leaving no gap for a change to fall into.
     */
    fun switchTo(sink: StateJournalSink, partStartTimeMs: Long)

    /**
     * Closes the open journal, where no part follows.
     */
    fun end()
}

/**
 * Makes the events an app's own log processors and exporters get of the changes a journal lists. Each call is made under
 * the recorder's lock, and does no more than make room for the event: it is built and emitted once its record has been
 * appended.
 */
interface StateEventQueue {

    /**
     * Reserves a slot for the event of change [record] (new [snapshot], prior value [previous]). Returns null if the
     * queue is full and the event is dropped.
     */
    fun changeEvent(record: JournalRecord.Change, snapshot: StateSnapshot, previous: JournalValue?): AppendCallback?

    /**
     * Reserves a slot for the snapshot event at the start of a part. Never dropped.
     */
    fun snapshotEvent(partStartTimeMs: Long, snapshot: StateSnapshot): AppendCallback
}
