package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalSettlement
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * An event made for an app's own exporters alone, which waits until its record in the journal has been appended, or will never be.
 */
sealed class StateEvent(
    val seq: Long,
    val timestampMs: Long,
    val snapshot: StateSnapshot,
    private val onSettled: () -> Unit,
) : JournalSettlement {

    @Volatile
    var status: Status = Status.PENDING
        private set

    override fun settled(written: Boolean) {
        status = if (written) Status.WRITTEN else Status.DROPPED
        onSettled()
    }

    /**
     * A recorded change: state name, new value, previous value (null on the first change) and the attributes describing the
     * previous value. [snapshot] is the snapshot taken after the change.
     */
    class Change(
        seq: Long,
        timestampMs: Long,
        snapshot: StateSnapshot,
        onSettled: () -> Unit,
        val name: String,
        val value: StateValue,
        val previous: StateValue?,
        val attributes: Map<String, String>,
    ) : StateEvent(seq, timestampMs, snapshot, onSettled)

    /**
     * Snapshot at a session part's start, with the opening record's seq.
     */
    class Snapshot(
        seq: Long,
        timestampMs: Long,
        snapshot: StateSnapshot,
        onSettled: () -> Unit,
    ) : StateEvent(seq, timestampMs, snapshot, onSettled)

    /**
     * Where an event's record stands.
     */
    enum class Status {
        PENDING,
        WRITTEN,
        DROPPED,
    }
}
