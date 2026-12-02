package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * The last [capacity] snapshots, newest last, written by one thread at a time under the recorder's lock and read by any thread with
 * no lock. A reader that finds a slot overwritten while it searches stops, since everything older has left the window.
 */
internal class StateWindow(private val capacity: Int, first: StateSnapshot) {

    private val slots = AtomicReferenceArray<StateSnapshot>(capacity)

    @Volatile
    private var inserted: Long = 0

    init {
        add(first)
    }

    /**
     * Adds [snapshot] as the newest, evicting the oldest once the window is full. Called under the recorder's lock.
     */
    fun add(snapshot: StateSnapshot) {
        val index = inserted
        slots.set((index % capacity).toInt(), snapshot)
        inserted = index + 1
    }

    /**
     * The newest snapshot recorded at or before [timeMs], or null when every snapshot the window holds was recorded after it.
     */
    fun find(timeMs: Long): StateSnapshot? {
        val count = inserted
        var newerSeq = Long.MAX_VALUE
        var offset = 1L
        while (offset <= capacity && offset <= count) {
            val snapshot = slots.get(((count - offset) % capacity).toInt()) ?: return null
            if (snapshot.seq >= newerSeq) {
                // overwritten by a newer snapshot since the search began
                return null
            }
            if (snapshot.recordedAtMs <= timeMs) {
                return snapshot
            }
            newerSeq = snapshot.seq
            offset++
        }
        return null
    }
}
