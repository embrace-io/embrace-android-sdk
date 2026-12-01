package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * The most recent snapshots, kept to find which one held at a time in the past. Only the recorder adds, under its lock; any
 * thread may look up without one.
 *
 * Snapshot n is kept in slot n % capacity, and successive snapshots have successive numbers, so a reader can tell a slot that
 * was overwritten while it looked by its number not being the one expected there.
 */
class StateWindow(private val capacity: Int = DEFAULT_CAPACITY) {

    private val slots = AtomicReferenceArray<StateSnapshot>(capacity)

    @Volatile
    var newest: StateSnapshot = StateSnapshot.EMPTY
        private set

    init {
        slots.set(0, StateSnapshot.EMPTY)
    }

    internal fun add(snapshot: StateSnapshot) {
        slots.set((snapshot.seq % capacity).toInt(), snapshot)
        newest = snapshot
    }

    /**
     * The snapshot that held at [timeMs]: the newest one recorded at or before it. Returns null when that is older than every
     * snapshot still kept. Before the first change has aged out, a time older than every change finds the empty snapshot.
     */
    fun at(timeMs: Long): StateSnapshot? {
        val latest = newest
        if (timeMs >= latest.recordedAtMs) {
            return latest
        }
        val oldest = maxOf(0L, latest.seq - capacity + 1)
        var seq = latest.seq - 1
        while (seq >= oldest) {
            val candidate = slots.get((seq % capacity).toInt()) ?: return null
            if (candidate.seq != seq) {
                return null
            }
            if (candidate.recordedAtMs <= timeMs) {
                return candidate
            }
            seq--
        }
        return null
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 64
    }
}
