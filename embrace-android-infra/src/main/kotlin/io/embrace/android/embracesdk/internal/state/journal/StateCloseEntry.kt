package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * What a part's end says of one state that has changes the part does not list.
 */
class StateCloseEntry(
    val name: String,
    val refusedChanges: Int,
    val reportedDrops: Int,
    val limit: Int?,
    val finalValue: StateValue?,
    val finalSequence: Long?,
)
