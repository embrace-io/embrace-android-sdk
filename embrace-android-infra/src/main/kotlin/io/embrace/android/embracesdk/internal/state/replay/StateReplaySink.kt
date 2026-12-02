package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * Turns what the recorder records into events for an app's own log receivers. The recorder calls it under its lock, so each call
 * only queues and never throws. An event is made once its record has been appended to [StateJournal].
 */
interface StateReplaySink {

    /**
     * A journal opened with [opening], at the moment [snapshot] holds. No event is made for a snapshot with no values.
     */
    fun onJournalOpened(journal: StateJournal, opening: StateJournalRecord.Opening, snapshot: StateSnapshot)

    /**
     * [change] was listed in [journal], producing [snapshot]. [previous] is the state's value before it, absent for its first.
     */
    fun onChange(
        journal: StateJournal,
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateEntry?,
    )
}
