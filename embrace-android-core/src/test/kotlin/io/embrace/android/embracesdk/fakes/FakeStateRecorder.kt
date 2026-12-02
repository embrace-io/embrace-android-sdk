package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * Numbers changes under one lock and hands each journal what it opens and closes with, as a recorder does, and records
 * every switch it is asked for.
 */
class FakeStateRecorder : StateRecorder {

    class Switch(val next: StateJournal?, val partStartTimeMs: Long)

    val switches: MutableList<Switch> = mutableListOf()

    private val lock = Any()
    private var open: StateJournal? = null
    private var seq = 0L
    private val values = LinkedHashMap<String, StateEntry>()

    fun change(name: String, value: String, timeMs: Long) = synchronized(lock) {
        seq++
        values[name] = StateEntry(name, value, false)
        open?.handOver(StateJournalRecord.Change(seq, timeMs, name, value, false, emptyMap()))
    }

    override fun switchJournal(next: StateJournal?, partStartTimeMs: Long) = synchronized(lock) {
        switches.add(Switch(next, partStartTimeMs))
        open?.handOver(StateJournalRecord.Close(seq, 0, emptyList(), null))
        open = next
        next?.handOver(StateJournalRecord.Opening(seq, partStartTimeMs, values.values.toList(), emptyMap()))
        Unit
    }

    override fun declaration(name: String): StateDeclaration? = null

    override fun currentSnapshot(): StateSnapshot = synchronized(lock) {
        StateSnapshot(seq, values.values.toList(), 0)
    }

    override fun snapshotAt(timeMs: Long): StateSnapshot = currentSnapshot()
}
