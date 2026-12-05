package io.embrace.android.embracesdk.internal.state.snapshot

import io.embrace.android.embracesdk.internal.state.model.StateKeys
import io.embrace.android.embracesdk.internal.state.model.StateValue

/**
 * State recovered from a dead process's journal, for a log the following launch emits on its behalf. The emitting
 * launch's live snapshot is never used for such a log.
 *
 * @param staleNames the states whose value here may not have been their last
 */
class DeadProcessStamp private constructor(
    val snapshot: StateSnapshot,
    val staleNames: Set<String>,
) {
    companion object {

        /**
         * For a log about another process that carries none of that process's values, and never this one's.
         */
        val NO_VALUES: DeadProcessStamp = DeadProcessStamp(StateSnapshot.EMPTY, emptySet())

        /**
         * @param values each state's last known value, ordered as the dead process's own stamps were
         */
        fun of(sequence: Long, values: Map<String, StateValue>, staleNames: Set<String>): DeadProcessStamp {
            val keys = values.keys.map(::StateKeys).toTypedArray()
            val snapshot = StateSnapshot(sequence, Long.MIN_VALUE, keys, values.values.toTypedArray())
            return DeadProcessStamp(snapshot, staleNames)
        }
    }
}
