package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * Told of what a part's journal lists, so that the same history can be given to the app's own log receivers.
 */
interface StateReplay {

    /**
     * A part's journal opened with [record].
     */
    fun onPartOpened(record: StateJournalRecord.Open)

    /**
     * A change was listed as [record], producing [snapshot]. [previous] is the value the state had, or null if it had none.
     * Returns false if the change was left out because too much is already waiting.
     */
    fun onChange(record: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): Boolean
}
