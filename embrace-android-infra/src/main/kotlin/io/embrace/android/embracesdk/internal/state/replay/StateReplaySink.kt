package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * Turns what the recorder records into events for an app's own log receivers. The recorder calls it under its lock, so each call
 * only adds to a queue that needs no lock, and never throws. An event waits on the entry it returns, which the recorder hands to
 * the journal in place of the bare record, and is emitted only once the journal settles that entry as written.
 */
interface StateReplaySink {

    /**
     * Queues the event for a journal that opened with [opening], at the moment [snapshot] holds. Returns null where no event is
     * made, as for a snapshot without values.
     */
    fun queueSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot): StateJournalEntry?

    /**
     * Queues the event for [change], which produced [snapshot]. [previous] is the state's value before it, absent for its first.
     * Returns null where the event is left out.
     */
    fun queueChange(
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateEntry?,
    ): StateJournalEntry?
}
