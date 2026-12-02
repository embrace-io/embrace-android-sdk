package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateEventEmitter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Records the sequence of each change it is asked to emit. Emitting happens on a worker, so the list is safe to read from
 * the test thread.
 */
internal class FakeStateEventEmitter : StateEventEmitter {

    val emittedChangeSequences = CopyOnWriteArrayList<Long>()

    override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot?) {
        emittedChangeSequences.add(change.sequence)
    }

    override fun emitSnapshot(open: StateJournalRecord.Open) = Unit
}
