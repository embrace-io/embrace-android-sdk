package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.journal.RecordSettlement
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.util.concurrent.CopyOnWriteArrayList

internal class FakeStateJournal : StateJournal {

    val records = CopyOnWriteArrayList<StateJournalRecord>()
    val settlements = CopyOnWriteArrayList<RecordSettlement?>()

    @Volatile
    var acceptsRecords = true

    @Volatile
    override var stopped = false

    @Volatile
    var appendFailure: Throwable? = null

    override fun append(record: StateJournalRecord, settlement: RecordSettlement?): Boolean {
        appendFailure?.let { throw it }
        if (!acceptsRecords) {
            return false
        }
        records.add(record)
        settlements.add(settlement)
        return true
    }

    fun changes(): List<StateJournalRecord.Change> = records.filterIsInstance<StateJournalRecord.Change>()

    fun limits(): List<StateJournalRecord.Limit> = records.filterIsInstance<StateJournalRecord.Limit>()

    fun opening(): StateJournalRecord.Opening = records.first() as StateJournalRecord.Opening

    fun close(): StateJournalRecord.Close = records.last() as StateJournalRecord.Close
}
