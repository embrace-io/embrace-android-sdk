package io.embrace.android.embracesdk.internal.state.journal

/**
 * What a part's journal does not list for one state: [refusedChanges] took a number and were kept out by a limit,
 * and [reportedDrops] are changes the state's instrumentation said it never passed on, which took none.
 *
 * [changeLimit] is set only if the state's own limit kept a change out. [finalValue] and [finalSequence] are set only
 * if a limit kept one out, since otherwise the journal lists every change that took a number.
 */
data class StateTally(
    val name: String,
    val refusedChanges: Int,
    val reportedDrops: Int,
    val changeLimit: Int?,
    val finalValue: StateValue?,
    val finalSequence: Long?,
)
