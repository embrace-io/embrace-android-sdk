package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * Turns one listed change, or the values a part opened with, into a record for the app's own log receivers.
 */
interface StateEventEmitter {

    /**
     * Emits the event for [change]. [after] holds every state's value once the change was made, when those are wanted.
     */
    fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot?)

    /**
     * Emits the event for the values a part opened with.
     */
    fun emitSnapshot(open: StateJournalRecord.Open)
}
