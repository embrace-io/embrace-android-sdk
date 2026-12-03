package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement

/**
 * An event that waits to be made for the app's log receivers, until the record it is the other form of is known to
 * be in its journal. With a [change] it is that change's event, and without one it is the event that gives every
 * state's value as a session part opens.
 *
 * [snapshot] holds the values after the change, or the values the part opened with. [timeMs] is when the change
 * happened as its reporter said, or when the part started.
 */
internal class PendingStateEvent(
    val change: StateJournalRecord.Change?,
    val snapshot: StateSnapshot,
    val timeMs: Long,
    val previousValue: String?,
    val previousGenerated: Boolean,
    private val onSettled: () -> Unit,
) : StateRecordSettlement {

    /**
     * Whether the record is in its journal: null until that is known, then true, or false if it never will be.
     */
    @Volatile
    var written: Boolean? = null
        private set

    override fun settle(written: Boolean) {
        this.written = written
        onSettled()
    }
}
