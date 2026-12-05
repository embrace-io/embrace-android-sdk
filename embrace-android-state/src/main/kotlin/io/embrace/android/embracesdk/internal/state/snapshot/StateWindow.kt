package io.embrace.android.embracesdk.internal.state.snapshot

import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * The most recent snapshots, so that a time in the recent past can be given the values that held then. Written by one
 * thread at a time, read by any number with no lock.
 */
internal class StateWindow : StateSnapshots {

    private val slots = AtomicReferenceArray<StateSnapshot?>(SIZE).apply { set(0, StateSnapshot.EMPTY) }

    @Volatile
    private var newest: StateSnapshot = StateSnapshot.EMPTY

    override fun current(): StateSnapshot = newest

    override fun at(timeMs: Long): StateSnapshot? {
        val latest = newest
        if (timeMs >= latest.recordedAtMs) {
            return latest
        }
        var sequence = latest.sequence - 1
        val oldest = (latest.sequence - SIZE + 1).coerceAtLeast(0)
        while (sequence >= oldest) {
            val snapshot = slots.get(slotOf(sequence))
            // a slot that no longer holds the number looked for was reused while this read ran, so the time is gone
            if (snapshot == null || snapshot.sequence != sequence) {
                return null
            }
            if (timeMs >= snapshot.recordedAtMs) {
                return snapshot
            }
            sequence--
        }
        return null
    }

    fun publish(snapshot: StateSnapshot) {
        slots.set(slotOf(snapshot.sequence), snapshot)
        newest = snapshot
    }

    private fun slotOf(sequence: Long): Int = (sequence % SIZE).toInt()

    companion object {
        const val SIZE: Int = 64
    }
}
