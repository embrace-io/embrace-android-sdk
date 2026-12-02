package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry

/**
 * A journal that takes every record and keeps none, so a benchmark of the recorder measures the recorder and not the writer.
 */
internal class DiscardingStateJournal : StateJournal {

    override val stopped: Boolean = false

    override fun handOver(entry: StateJournalEntry): HandOverResult {
        // nothing is written, so whatever waits on the record is told so at once
        entry.settle(false)
        return HandOverResult.HANDED_OVER
    }
}
