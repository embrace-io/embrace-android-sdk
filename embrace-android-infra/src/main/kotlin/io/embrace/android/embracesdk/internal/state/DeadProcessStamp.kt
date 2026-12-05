package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * State stamp for a log describing a dead process: the latest journaled values, numbered with the journal's maximum sequence, and the
 * names whose journaled value may be out of date.
 */
class DeadProcessStamp(
    val snapshot: StateSnapshot,
    val staleNames: Set<String>,
)
