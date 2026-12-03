package io.embrace.android.embracesdk.internal.state

/**
 * Where a log or a span reads state from. Neither call takes a lock.
 */
interface StateSnapshotSource {

    /** The snapshot after the last change made. */
    fun current(): StateSnapshot

    /**
     * The snapshot that held at [timeMs] on the SDK's clock, or null if that time is older than the snapshots kept.
     */
    fun at(timeMs: Long): StateSnapshot?
}
