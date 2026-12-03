package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A replay that keeps what it is told. Set [full] to make it leave change events out.
 */
class FakeStateReplay(
    @Volatile var full: Boolean = false,
) : StateReplay {

    class ListedChange(
        val change: StateJournalRecord.Change,
        val after: StateSnapshot,
        val previousValue: String?,
        val previousGenerated: Boolean,
    )

    val openedParts: MutableList<Pair<Long, StateSnapshot>> = CopyOnWriteArrayList()
    val listedChanges: MutableList<ListedChange> = CopyOnWriteArrayList()
    val settled: MutableList<Boolean> = CopyOnWriteArrayList()

    override fun partOpened(partStartTimeMs: Long, snapshot: StateSnapshot): StateRecordSettlement {
        openedParts += partStartTimeMs to snapshot
        return StateRecordSettlement { settled += it }
    }

    override fun changeListed(
        change: StateJournalRecord.Change,
        after: StateSnapshot,
        previousValue: String?,
        previousGenerated: Boolean,
    ): StateRecordSettlement? {
        if (full) {
            return null
        }
        listedChanges += ListedChange(change, after, previousValue, previousGenerated)
        return StateRecordSettlement { settled += it }
    }
}
