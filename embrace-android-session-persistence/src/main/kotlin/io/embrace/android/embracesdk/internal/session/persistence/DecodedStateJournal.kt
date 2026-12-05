package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalLimitData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData

/**
 * Decoded contents of one session part's `state_journal.pb` file.
 */
data class DecodedStateJournal(
    val open: JournalOpenData,
    val changes: List<JournalChangeData>,
    val limits: List<JournalLimitData>,
    val close: JournalCloseData?,
    val showsStopped: Boolean,
    val highestSeq: Long,
    val latestValues: List<StateEntry>,
    val staleStates: Set<String>,
) {
    val isTruncated: Boolean
        get() = close == null

    fun toDeadProcessStateStamp(): DeadProcessStateStamp? {
        if (latestValues.isEmpty()) {
            return null
        }
        return DeadProcessStateStamp(
            seq = highestSeq,
            entries = latestValues,
            staleStates = staleStates,
        )
    }
}
