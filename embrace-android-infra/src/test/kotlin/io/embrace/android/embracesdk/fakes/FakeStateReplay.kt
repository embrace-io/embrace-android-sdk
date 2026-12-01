package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import java.util.concurrent.CopyOnWriteArrayList

internal class FakeStateReplay : StateReplay {
    val opened = CopyOnWriteArrayList<StateJournalRecord.Open>()
    val changes = CopyOnWriteArrayList<Triple<StateJournalRecord.Change, StateSnapshot, StateValue?>>()

    @Volatile
    var full = false

    override fun onPartOpened(record: StateJournalRecord.Open) {
        opened.add(record)
    }

    override fun onChange(record: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): Boolean {
        if (full) {
            return false
        }
        changes.add(Triple(record, snapshot, previous))
        return true
    }
}
