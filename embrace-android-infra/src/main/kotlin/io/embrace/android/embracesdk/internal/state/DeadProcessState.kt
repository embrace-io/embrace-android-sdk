package io.embrace.android.embracesdk.internal.state

/**
 * The state a process had when it died, as far as what it left on disk says.
 *
 * @param values each state's last known value, numbered with the highest change number known
 * @param possiblyStale names of states to flag with `emb.app.state.stale.<name>`
 */
class DeadProcessState(
    val values: StateSnapshot,
    val possiblyStale: Set<String>,
)
