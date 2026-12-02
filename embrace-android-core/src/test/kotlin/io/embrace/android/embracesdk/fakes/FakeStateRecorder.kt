package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Numbers changes under one lock and hands each journal what it opens and closes with, as a recorder does, and records
 * every switch it is asked for.
 */
class FakeStateRecorder : StateRecorder {

    class Switch(val next: StateJournal?, val partStartTimeMs: Long)

    val switches: MutableList<Switch> = mutableListOf()

    /** Each opening handed over, with the journal it went to and what that journal settled it as, once it has. */
    val openings: MutableList<HandedOpening> = CopyOnWriteArrayList()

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
        next?.let { journal ->
            val opening = HandedOpening(
                journal,
                StateJournalRecord.Opening(PROCESS_IDENTIFIER, seq, partStartTimeMs, values.values.toList(), emptyMap()),
            )
            openings.add(opening)
            journal.handOver(opening)
        }
        Unit
    }

    override fun declaration(name: String): StateDeclaration? = null

    override fun currentSnapshot(): StateSnapshot = synchronized(lock) {
        StateSnapshot(seq, values.values.toList(), 0)
    }

    override fun snapshotAt(timeMs: Long): StateSnapshot = currentSnapshot()

    class HandedOpening(val journal: StateJournal, override val record: StateJournalRecord.Opening) : StateJournalEntry {
        @Volatile
        var written: Boolean? = null

        override fun settle(written: Boolean) {
            this.written = written
        }
    }

    companion object {
        const val PROCESS_IDENTIFIER: String = "test-process"
    }
}
