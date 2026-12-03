package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A journal that keeps what it is handed in memory. Set [accepting] to false to make the next hand-over fail.
 */
class FakeStateJournal(
    @Volatile var accepting: Boolean = true,
) : StateJournal {

    val records: MutableList<StateJournalRecord> = CopyOnWriteArrayList()
    val settlements: MutableList<StateRecordSettlement?> = CopyOnWriteArrayList()

    @Volatile
    override var stopped: Boolean = false

    val opening: StateJournalRecord.Opening? get() = records.filterIsInstance<StateJournalRecord.Opening>().singleOrNull()
    val changes: List<StateJournalRecord.Change> get() = records.filterIsInstance<StateJournalRecord.Change>()
    val limits: List<StateJournalRecord.LimitReached> get() = records.filterIsInstance<StateJournalRecord.LimitReached>()
    val close: StateJournalRecord.Close? get() = records.filterIsInstance<StateJournalRecord.Close>().singleOrNull()

    override fun handOver(record: StateJournalRecord, settlement: StateRecordSettlement?): Boolean {
        if (!accepting) {
            stopped = true
            settlement?.settle(false)
            return false
        }
        records += record
        settlements += settlement
        return true
    }

    /**
     * Settles every record handed over so far, as a writer does once it has appended them.
     */
    fun settleAll(written: Boolean = true) {
        settlements.forEach { it?.settle(written) }
        settlements.clear()
    }
}
