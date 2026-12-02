package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.util.Collections

/**
 * Keeps what it is handed. [failAfter] records are taken before a hand-over fails, and every later one is refused.
 */
internal class FakeStateJournal(
    private val failAfter: Int = Int.MAX_VALUE,
    private val throwOnFailure: Boolean = false,
) : StateJournal {

    val records: MutableList<StateJournalRecord> = Collections.synchronizedList(mutableListOf())
    var attempts: Int = 0
        private set
    private var stopped = false

    override fun handOver(record: StateJournalRecord): HandOverResult {
        attempts++
        if (stopped) {
            return HandOverResult.REFUSED
        }
        if (records.size >= failAfter) {
            stopped = true
            if (throwOnFailure) {
                error("writer failed")
            }
            return HandOverResult.STOPPED_NOW
        }
        records.add(record)
        return HandOverResult.HANDED_OVER
    }

    inline fun <reified T : StateJournalRecord> recordsOf(): List<T> = records.filterIsInstance<T>()
}
