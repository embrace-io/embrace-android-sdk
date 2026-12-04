package io.embrace.android.embracesdk.internal.state

/**
 * Lock-free reader over the current state snapshot and recent snapshot window, plus the dispatch
 * point for hosted SDK state reports.
 */
interface StateSnapshotReader {

    /**
     * Returns the latest published snapshot without taking any lock.
     */
    fun currentSnapshot(): StateSnapshot

    /**
     * Returns the snapshot in force at [timeMs] on the SDK clock, or null if [timeMs] is older than
     * the retained window. Takes no lock.
     */
    fun snapshotAt(timeMs: Long): StateSnapshot?

    /**
     * Dispatches a hosted SDK state report to the declared data source for [name], if one exists and
     * accepts hosted reports.
     */
    fun reportHostedState(name: String?, value: String?, timestampMs: Long)
}
