package io.embrace.android.embracesdk.internal.state.snapshot

/**
 * Reads the recorder's snapshots without its lock.
 */
interface StateSnapshotReader {

    /**
     * The current snapshot, which is [StateSnapshot.EMPTY] until the first change.
     */
    fun current(): StateSnapshot

    /**
     * Looks up the snapshot in force at [timeMs] (SDK clock), or null when [timeMs] is older than the retained history. A timestamp
     * equal to a change's resolves to the snapshot including that change.
     */
    fun at(timeMs: Long): StateSnapshot?
}
