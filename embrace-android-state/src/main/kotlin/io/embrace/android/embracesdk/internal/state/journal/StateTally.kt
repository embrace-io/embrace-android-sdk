package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.model.StateValue

/**
 * What a part's journal does not list of one state: the changes a limit kept out and the changes the state's
 * instrumentation said it never passed on.
 *
 * The last three are set only when one of the state's changes was kept out, where the listed changes no longer lead to
 * its final value.
 */
data class StateTally(
    val name: String,
    val refusedChanges: Int,
    val reportedDrops: Int,
    val ownLimit: Int?,
    val finalValue: StateValue?,
    val finalSequence: Long?,
)
