package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import java.util.Collections

internal class FakeStateReplaySink : StateReplaySink {

    val openings: MutableList<Pair<StateJournalRecord.Opening, StateSnapshot>> = Collections.synchronizedList(mutableListOf())
    val changes: MutableList<Change> = Collections.synchronizedList(mutableListOf())

    override fun onJournalOpened(journal: StateJournal, opening: StateJournalRecord.Opening, snapshot: StateSnapshot) {
        openings.add(opening to snapshot)
    }

    override fun onChange(journal: StateJournal, change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?) {
        changes.add(Change(change, snapshot, previous))
    }

    class Change(val record: StateJournalRecord.Change, val snapshot: StateSnapshot, val previous: StateEntry?)
}
