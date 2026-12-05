package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Ring buffer of the most recent [size] snapshots with their record times, used to look up the snapshot in force at a timestamp.
 * It is seeded with the empty snapshot at the earliest possible time, so lookups before the first change find no values until the
 * ring wraps.
 *
 * Single writer (under the recorder's lock), lock-free readers. Consecutive sequence numbers let a reader detect that a slot was
 * overwritten mid-read and treat the lookup as out of range.
 */
internal class StateWindow(private val size: Int = StateLimits.WINDOW_SIZE) {

    private val slots = AtomicReferenceArray<Entry>(size)

    @Volatile
    private var current: Entry = Entry(StateSnapshot.EMPTY, Long.MIN_VALUE, 0)

    init {
        slots.set(0, current)
    }

    val currentSnapshot: StateSnapshot
        get() = current.snapshot

    /**
     * Adds [snapshot] with its recording time [recordedAtMs]. Only called while holding the recorder lock.
     */
    fun add(snapshot: StateSnapshot, recordedAtMs: Long) {
        val entry = Entry(snapshot, recordedAtMs, (current.slot + 1) % size)
        slots.set(entry.slot, entry)
        current = entry
    }

    /**
     * Returns the snapshot in force at [timeMs], or null when [timeMs] predates the buffer. Equal timestamps resolve to the latest
     * snapshot recorded at that millisecond.
     */
    fun at(timeMs: Long): StateSnapshot? {
        val newest = current
        if (timeMs >= newest.recordedAtMs) {
            return newest.snapshot
        }
        for (distance in 1 until size) {
            val entry = slots.get(Math.floorMod(newest.slot - distance, size)) ?: return null
            if (entry.snapshot.seq != newest.snapshot.seq - distance) {
                return null
            }
            if (timeMs >= entry.recordedAtMs) {
                return entry.snapshot
            }
        }
        return null
    }

    private class Entry(val snapshot: StateSnapshot, val recordedAtMs: Long, val slot: Int)
}
