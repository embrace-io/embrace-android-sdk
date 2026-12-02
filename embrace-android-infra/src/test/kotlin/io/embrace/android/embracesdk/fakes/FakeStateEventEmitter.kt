package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateEventEmitter

/**
 * Describes each event it is asked to emit as a line in [emitted], and fails on a change whose value text is [failOn].
 */
internal class FakeStateEventEmitter : StateEventEmitter {

    val emitted = mutableListOf<String>()
    var failOn: String? = null

    override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot?) {
        if (change.value.text == failOn) {
            error("receiver failed")
        }
        emitted.add("change ${change.sequence} ${previous?.text} ${after?.sequence}")
    }

    override fun emitSnapshot(open: StateJournalRecord.Open) {
        emitted.add("snapshot ${open.sequence}")
    }
}
