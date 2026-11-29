package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Where the current snapshot and the snapshot that held at a recent time are read from, with no lock.
 */
interface StateSnapshotSource {

    /**
     * The snapshot as of the last change.
     */
    fun current(): StateSnapshot

    /**
     * The snapshot that held at [timeMs], or null when that time is older than every snapshot still kept. A time equal to
     * the moment a change was recorded gets the snapshot that change produced.
     */
    fun at(timeMs: Long): StateSnapshot?
}

/**
 * A bounded history of the latest snapshots with the time each was recorded. [add] must be called by one thread at a time
 * (the owner holds a lock for that); reads from any thread need no lock.
 *
 * It starts out containing the empty snapshot, so while fewer than [capacity] changes have been made, a lookup for a time
 * earlier than the first change finds a snapshot with no state values.
 */
class StateWindow(private val capacity: Int = STATE_WINDOW_SIZE) : StateSnapshotSource {

    private class Entry(val snapshot: StateSnapshot, val recordedAtMs: Long)

    private val entries = AtomicReferenceArray<Entry?>(capacity)

    /**
     * The entry of the last change, which is all that a time of now or later needs.
     */
    @Volatile
    private var newest = Entry(StateSnapshot.EMPTY, Long.MIN_VALUE)

    /**
     * How many snapshots have ever been added, the empty one included. The newest is at this less one, modulo [capacity].
     */
    @Volatile
    private var added = 1L

    init {
        entries.set(0, newest)
    }

    /**
     * Makes [snapshot] the current one, recorded at [recordedAtMs]. Callers must add in the order of the snapshots' numbers,
     * one at a time.
     */
    fun add(snapshot: StateSnapshot, recordedAtMs: Long) {
        val next = added
        val entry = Entry(snapshot, recordedAtMs)
        entries.set((next % capacity).toInt(), entry)
        newest = entry
        added = next + 1
    }

    override fun current(): StateSnapshot = newest.snapshot

    override fun at(timeMs: Long): StateSnapshot? {
        val latest = newest
        if (latest.recordedAtMs <= timeMs) {
            return latest.snapshot
        }
        var position = added - 1
        var newerSeq = Long.MAX_VALUE
        var remaining = capacity
        while (remaining > 0 && position >= 0) {
            val entry = entries.get((position % capacity).toInt()) ?: return null
            val seq = entry.snapshot.seq

            // an entry numbered at or above the one after it was written over while this read was under way,
            // so everything from here back is no longer kept
            if (seq >= newerSeq) {
                return null
            }
            if (entry.recordedAtMs <= timeMs) {
                return entry.snapshot
            }
            newerSeq = seq
            position--
            remaining--
        }
        return null
    }
}
