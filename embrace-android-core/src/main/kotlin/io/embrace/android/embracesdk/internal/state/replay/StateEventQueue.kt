package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * Queue of replay events for app exporters. Called with the recorder lock held, so each call only allocates or enqueues.
 */
interface StateEventQueue {

    /** The event of [change], to hand to the journal with the change's record. */
    fun changeEvent(change: JournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): StateEvent

    /** Snapshot event for a new session part, queued alongside the journal's opening record. */
    fun snapshotEvent(seq: Long, partStartMs: Long, snapshot: StateSnapshot): StateEvent

    /**
     * Enqueues [event] for emission after its record is written. Returns false if a change event was rejected because the queue is
     * full; snapshot events are always accepted.
     */
    fun tell(event: StateEvent): Boolean
}
