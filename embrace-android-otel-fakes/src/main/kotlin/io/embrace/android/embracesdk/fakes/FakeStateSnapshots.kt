package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshots

/**
 * Gives whichever snapshot a test last set, for now and for any earlier time.
 */
class FakeStateSnapshots(
    @Volatile var snapshot: StateSnapshot = StateSnapshot.EMPTY,
) : StateSnapshots {

    override fun current(): StateSnapshot = snapshot

    override fun at(timeMs: Long): StateSnapshot? = snapshot

    companion object {
        /**
         * A snapshot of [values], each a state's name with its value, in order.
         */
        fun snapshotOf(sequence: Long, vararg values: Pair<String, StateValue>): StateSnapshot =
            DeadProcessStamp.of(sequence, linkedMapOf(*values), emptySet()).snapshot
    }
}
