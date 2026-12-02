package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * A journal that takes every record and keeps none, so a benchmark of the recorder measures the recorder and not the writer.
 */
internal class DiscardingStateJournal : StateJournal {
    override fun handOver(record: StateJournalRecord): HandOverResult = HandOverResult.HANDED_OVER
}
