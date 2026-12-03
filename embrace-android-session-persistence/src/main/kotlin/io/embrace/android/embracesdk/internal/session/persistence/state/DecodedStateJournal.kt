package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateStamp
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateValue

/**
 * What was read back from a session part's state journal: its [opening], the [changes] it lists in order, the
 * [limits] it says were reached, and its [close] if the part's end was recorded.
 *
 * [stopShown] is set when the journal's content shows the writer stopped in a live process, so a state may
 * have changed after the last change it lists. [dropped] holds the complete frames the read passed over, in file
 * order: none of them is in [changes] or [limits], and nothing else here says they were there. [readFailed] is set
 * when the read could not get past a later record, for an IO error or for a frame with no locatable end.
 */
class DecodedStateJournal(
    val opening: StateJournalRecord.Opening,
    val changes: List<StateJournalRecord.Change>,
    val limits: List<StateJournalRecord.LimitReached>,
    val close: StateJournalRecord.Close?,
    val stopShown: Boolean,
    val dropped: List<DroppedStateRecord>,
    val readFailed: Boolean,
) {
    /**
     * The highest number of any change the journal knows of: where it opened, the last change it lists, the first
     * change each limit kept out, and the last change made if the part's end was recorded.
     */
    val highestSequence: Long = maxOf(
        opening.sequence,
        changes.lastOrNull()?.sequence ?: 0L,
        limits.maxOfOrNull { it.sequence } ?: 0L,
        close?.sequence ?: 0L,
    )

    /**
     * The last value the journal lists for each state, numbered with [highestSequence], or null if it lists no value.
     *
     * A value a limit kept out is not in the journal, so a state past its own limit, or any state once the limit
     * across states was reached, may have had a later value than the one listed. So may any state if the journal shows
     * that it stopped. Those states are named as stale.
     */
    fun lastListedState(): StateStamp? {
        val values = LinkedHashMap<String, StateValue>()
        opening.values.forEach { values[it.name] = it }
        changes.forEach { values[it.name] = StateValue(it.name, it.value, it.generated) }
        if (values.isEmpty()) {
            return null
        }
        val stale = if (stopShown || limits.any { it.name == null }) {
            values.keys.toList()
        } else {
            limits.mapNotNull { it.name }.filter(values::containsKey).distinct()
        }
        val snapshot = StateSnapshot.of(
            sequence = highestSequence,
            names = values.keys.toList(),
            values = values.values.map { it.value },
            generated = values.values.map { it.generated },
        )
        return StateStamp(snapshot, stale)
    }
}
