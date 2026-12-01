package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * The most recent snapshots, so that a time in the recent past can be matched to the values that held then. One thread adds at
 * a time, and any thread reads with no lock.
 */
internal class SnapshotWindow(private val capacity: Int) {

    private val slots = AtomicReferenceArray<StateSnapshot?>(capacity)

    @Volatile
    private var newest = 0L

    init {
        slots.set(0, StateSnapshot.EMPTY)
    }

    /**
     * Adds [snapshot], whose number must be one above the last added.
     */
    fun add(snapshot: StateSnapshot) {
        slots.set(slot(snapshot.sequence), snapshot)
        newest = snapshot.sequence
    }

    /**
     * The newest snapshot made at or before [timeMs], or null when every snapshot still held is newer than that.
     */
    fun find(timeMs: Long): StateSnapshot? {
        var sequence = newest
        val oldest = (sequence - capacity + 1).coerceAtLeast(0)
        while (sequence >= oldest) {
            val snapshot = slots.get(slot(sequence))

            // a slot holding another number was reused while this read was under way, so what it held has left the window
            if (snapshot == null || snapshot.sequence != sequence) {
                return null
            }
            if (snapshot.recordedAtMs <= timeMs) {
                return snapshot
            }
            sequence--
        }
        return null
    }

    private fun slot(sequence: Long): Int = (sequence % capacity).toInt()
}
