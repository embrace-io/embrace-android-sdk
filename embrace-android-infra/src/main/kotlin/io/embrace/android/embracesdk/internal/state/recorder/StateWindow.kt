package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateSnapshot

/**
 * A fixed-size history of recent snapshots, used to resolve a past timestamp to the snapshot that was current then.
 * A timestamp older than the history resolves to null.
 *
 * One thread adds at a time, under the recorder's lock. Any thread reads, with no lock.
 */
internal class StateWindow {

    // A snapshot's sequence number picks its slot, so a reader can tell a slot that has been reused since it started
    // looking: the snapshot it finds there has another number.
    private val slots = arrayOfNulls<StateSnapshot>(StateLimits.WINDOW_SIZE).also { it[0] = StateSnapshot.EMPTY }

    /**
     * Adds [snapshot], whose number is one above the last added. The caller publishes the snapshot as current only
     * after this returns, so that a reader which starts from the current snapshot finds every slot behind it written.
     */
    fun add(snapshot: StateSnapshot) {
        slots[slotOf(snapshot.sequence)] = snapshot
    }

    /**
     * The newest snapshot recorded at or before [timeMs], looking back from [newest], or null if none kept is that old.
     * A time equal to the moment a change was recorded gets the snapshot that change produced.
     */
    fun at(newest: StateSnapshot, timeMs: Long): StateSnapshot? {
        if (timeMs >= newest.recordedAtMs) {
            return newest
        }
        var number = newest.sequence - 1
        val oldest = maxOf(newest.sequence - (StateLimits.WINDOW_SIZE - 1), 0L)
        while (number >= oldest) {
            val candidate = slots[slotOf(number)]
            if (candidate == null || candidate.sequence != number) {
                // overwritten by a change made while this read was under way, so the time is now older than what is kept
                return null
            }
            if (timeMs >= candidate.recordedAtMs) {
                return candidate
            }
            number--
        }
        return null
    }

    private fun slotOf(sequence: Long): Int = (sequence % StateLimits.WINDOW_SIZE).toInt()
}
