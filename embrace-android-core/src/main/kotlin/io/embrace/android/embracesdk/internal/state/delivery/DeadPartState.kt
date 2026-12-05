package io.embrace.android.embracesdk.internal.state.delivery

import io.embrace.android.embracesdk.internal.state.DeadProcessStamp

/**
 * Data a dead part's journal contributes to resurrection: whether it was read, the end sequence for unfinished spans (the journal's
 * maximum), the native crash stamp, and the process id for the crash log (null if unknown).
 */
class DeadPartState(
    val journalRead: Boolean,
    val endSeq: Long,
    val stamp: DeadProcessStamp?,
    val processIdentifier: String?,
)
