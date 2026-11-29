package io.embrace.android.embracesdk.internal.state

import java.util.Collections

/**
 * A journal that records what it is handed. Journals given the same [log] share it, which preserves the arrival order of records
 * across journals.
 */
internal class FakeStateJournal(
    val id: Int = 0,
    val log: MutableList<Pair<Int, JournalRecord>> = Collections.synchronizedList(mutableListOf()),
    @Volatile override var stopped: Boolean = false,
) : StateJournal {

    val records: List<JournalRecord>
        get() = synchronized(log) { log.filter { it.first == id }.map { it.second } }

    val opens: List<JournalRecord.Open> get() = records.filterIsInstance<JournalRecord.Open>()
    val changes: List<JournalRecord.Change> get() = records.filterIsInstance<JournalRecord.Change>()
    val limits: List<JournalRecord.Limit> get() = records.filterIsInstance<JournalRecord.Limit>()
    val closes: List<JournalRecord.Close> get() = records.filterIsInstance<JournalRecord.Close>()

    override fun append(record: JournalRecord): JournalTicket {
        log.add(id to record)
        return JournalTicket(record).also { it.outcome = JournalTicket.APPENDED }
    }
}

/**
 * A replay that records what it is told.
 */
internal class FakeStateReplay(
    @Volatile var emitsChanges: Boolean = true,
) : StateReplay {

    class Change(val change: JournalRecord.Change, val previous: StateValue?, val snapshot: StateSnapshot)

    val opens: MutableList<Pair<JournalTicket, StateSnapshot>> = Collections.synchronizedList(mutableListOf())
    val changes: MutableList<Change> = Collections.synchronizedList(mutableListOf())

    override fun onPartOpen(ticket: JournalTicket, startMs: Long, snapshot: StateSnapshot) {
        opens.add(ticket to snapshot)
    }

    override fun onChange(
        ticket: JournalTicket,
        change: JournalRecord.Change,
        previous: StateValue?,
        snapshot: StateSnapshot,
    ): Boolean {
        changes.add(Change(change, previous, snapshot))
        return emitsChanges
    }
}
