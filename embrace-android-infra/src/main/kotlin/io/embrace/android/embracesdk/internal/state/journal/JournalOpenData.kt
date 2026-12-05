package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateEntry

/**
 * Data for a journal opening record.
 */
data class JournalOpenData(
    val processIdentifier: String,
    val initialSeq: Long,
    val partStartTimeMs: Long,
    val initialValues: List<StateEntry>,
    val notInSessionCounts: Map<String, Int>,
)
