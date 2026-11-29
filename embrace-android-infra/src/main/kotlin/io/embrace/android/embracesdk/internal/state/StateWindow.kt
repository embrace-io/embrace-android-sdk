package io.embrace.android.embracesdk.internal.state

/**
 * The recorder's most recent [capacity] snapshots, each with the time it was recorded, used to look up state at a given time.
 *
 * It starts with the empty snapshot, so a time before the first change resolves to no values. Writes happen under the recorder's
 * lock and replace the whole array, so reads need no lock and always see a consistent window.
 */
internal class StateWindow(private val capacity: Int) {

    private class Entry(val snapshot: StateSnapshot, val recordedAtMs: Long)

    @Volatile
    private var entries: Array<Entry> = arrayOf(Entry(StateSnapshot.EMPTY, Long.MIN_VALUE))

    /**
     * Adds [snapshot] recorded at [recordedAtMs], dropping the oldest when full. Call under the recorder's lock.
     */
    fun add(snapshot: StateSnapshot, recordedAtMs: Long) {
        val current = entries
        val next = if (current.size < capacity) {
            current.copyOf(current.size + 1)
        } else {
            arrayOfNulls<Entry>(capacity).also { System.arraycopy(current, 1, it, 0, capacity - 1) }
        }
        next[next.size - 1] = Entry(snapshot, recordedAtMs)
        @Suppress("UNCHECKED_CAST")
        entries = next as Array<Entry>
    }

    /**
     * The newest (current) snapshot.
     */
    fun newest(): StateSnapshot = entries.last().snapshot

    /**
     * The snapshot in effect at [timeMs]: the newest one recorded at or before it, so a time equal to a change's
     * counts as after that change. Returns `null` if [timeMs] is older than the oldest snapshot kept.
     */
    fun at(timeMs: Long): StateSnapshot? {
        val current = entries
        for (i in current.indices.reversed()) {
            if (current[i].recordedAtMs <= timeMs) {
                return current[i].snapshot
            }
        }
        return null
    }
}
