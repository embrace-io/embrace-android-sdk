package io.embrace.android.embracesdk.internal.state.snapshot

/**
 * Read access to the values the recorder holds. Neither call takes a lock.
 */
interface StateSnapshots {

    /**
     * Every state's value now.
     */
    fun current(): StateSnapshot

    /**
     * Every state's value at [timeMs] by the SDK's clock, or null if that moment is older than the snapshots kept.
     */
    fun at(timeMs: Long): StateSnapshot?
}
