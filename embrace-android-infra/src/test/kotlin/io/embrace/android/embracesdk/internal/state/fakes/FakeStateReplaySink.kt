package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import java.util.Collections

/**
 * Keeps every event it is asked to queue, with what its journal later settled it as.
 */
internal class FakeStateReplaySink : StateReplaySink {

    val openings: MutableList<Pair<StateJournalRecord.Opening, StateSnapshot>> = Collections.synchronizedList(mutableListOf())
    val changes: MutableList<Change> = Collections.synchronizedList(mutableListOf())

    /** Whether each queued event's record was written, in the order they were settled; null for an event never settled. */
    val settled: MutableList<Pair<StateJournalRecord, Boolean>> = Collections.synchronizedList(mutableListOf())

    override fun queueSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot): StateJournalEntry {
        openings.add(opening to snapshot)
        return RecordedEntry(opening)
    }

    override fun queueChange(change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?): StateJournalEntry {
        changes.add(Change(change, snapshot, previous))
        return RecordedEntry(change)
    }

    class Change(val record: StateJournalRecord.Change, val snapshot: StateSnapshot, val previous: StateEntry?)

    private inner class RecordedEntry(override val record: StateJournalRecord) : StateJournalEntry {
        override fun settle(written: Boolean) {
            settled.add(record to written)
        }
    }
}
