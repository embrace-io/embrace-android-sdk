package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A journal that keeps and settles records as [FakeStateJournal] does until one matches [failAfter]. That one is kept and
 * settled as written too, but its hand-over is reported as failed, and nothing is taken after it.
 */
internal class FakeLateFailingStateJournal(private val failAfter: (StateJournalRecord) -> Boolean) : StateJournal {

    val records = CopyOnWriteArrayList<StateJournalRecord>()
    private val stopClaimed = AtomicBoolean()
    private val stopped = AtomicBoolean()

    override fun offer(record: StateJournalRecord): Boolean {
        if (stopped.get()) {
            record.resolve(false)
            return false
        }
        records.add(record)
        record.resolve(true)
        if (failAfter(record)) {
            stopped.set(true)
            return false
        }
        return true
    }

    override fun claimStop(): Boolean = stopClaimed.compareAndSet(false, true)
}
