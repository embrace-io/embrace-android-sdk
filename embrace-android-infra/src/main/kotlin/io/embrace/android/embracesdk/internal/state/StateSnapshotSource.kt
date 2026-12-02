package io.embrace.android.embracesdk.internal.state

/**
 * Reads the recorder's snapshots without taking its lock.
 */
interface StateSnapshotSource {

    /**
     * The snapshot that holds now.
     */
    fun currentSnapshot(): StateSnapshot

    /**
     * The snapshot that held at [timeMs] on the SDK's clock, or null when that time is older than the snapshots the recorder keeps.
     */
    fun snapshotAt(timeMs: Long): StateSnapshot?
}
