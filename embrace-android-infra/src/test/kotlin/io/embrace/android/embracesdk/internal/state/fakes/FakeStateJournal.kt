package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.util.Collections

/**
 * Keeps what it is handed, and settles each entry it keeps as written. [failAfter] records are taken before a hand-over fails,
 * and every later one is refused and settled as dropped. [stopOnWorker] stands for a writer that stopped on its own worker.
 */
internal class FakeStateJournal(
    private val failAfter: Int = Int.MAX_VALUE,
    private val throwOnFailure: Boolean = false,
) : StateJournal {

    val records: MutableList<StateJournalRecord> = Collections.synchronizedList(mutableListOf())
    var attempts: Int = 0
        private set

    @Volatile
    private var failed = false

    override val stopped: Boolean
        get() = failed

    override fun handOver(entry: StateJournalEntry): HandOverResult {
        attempts++
        if (failed) {
            entry.settle(false)
            return HandOverResult.REFUSED
        }
        if (records.size >= failAfter) {
            failed = true
            if (throwOnFailure) {
                error("writer failed")
            }
            entry.settle(false)
            return HandOverResult.STOPPED_NOW
        }
        records.add(entry.record)
        entry.settle(true)
        return HandOverResult.HANDED_OVER
    }

    fun stopOnWorker() {
        failed = true
    }

    inline fun <reified T : StateJournalRecord> recordsOf(): List<T> = records.filterIsInstance<T>()
}
