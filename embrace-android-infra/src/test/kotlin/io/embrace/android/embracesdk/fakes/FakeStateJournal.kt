package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A journal that keeps what it is offered in memory and settles each record as written at once.
 */
internal class FakeStateJournal(private val accept: (StateJournalRecord) -> Boolean = { true }) : StateJournal {

    val records = CopyOnWriteArrayList<StateJournalRecord>()
    private val stopClaimed = AtomicBoolean()

    val changes: List<StateJournalRecord.Change>
        get() = records.filterIsInstance<StateJournalRecord.Change>()

    val open: StateJournalRecord.Open
        get() = records.first() as StateJournalRecord.Open

    val close: StateJournalRecord.Close?
        get() = records.lastOrNull() as? StateJournalRecord.Close

    override fun offer(record: StateJournalRecord): Boolean {
        if (!accept(record)) {
            return false
        }
        records.add(record)
        record.resolve(true)
        return true
    }

    override fun claimStop(): Boolean = stopClaimed.compareAndSet(false, true)
}
