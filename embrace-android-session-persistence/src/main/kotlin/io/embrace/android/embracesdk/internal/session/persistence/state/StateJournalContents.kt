package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * The usable prefix of a session part's journal: its [opening], the [changes] and [limits] that follow, and its [close]
 * where one was reached.
 *
 * [showsStop] separates a journal that ended early while its process kept running (stop marker, corruption, a sequence
 * that did not increase, or a read that failed part way through a later record) from one that simply ends, as a kill
 * leaves it. [readFailed] says the last of those, which is counted as a journal left unread though its prefix is used.
 */
class StateJournalContents(
    val opening: StateJournalRecord.Opening,
    val changes: List<StateJournalRecord.Change>,
    val limits: List<StateJournalRecord.Limit>,
    val close: StateJournalRecord.Close?,
    val showsStop: Boolean,
    val readFailed: Boolean,
) {

    /** True when the journal has no closing record. */
    val cutShort: Boolean
        get() = close == null

    /**
     * The largest sequence number found in any record: the opening, the final change, each limit record, and the close
     * when present.
     */
    val highestSeq: Long
        get() {
            var highest = opening.seq
            changes.lastOrNull()?.let { highest = maxOf(highest, it.seq) }
            limits.forEach { highest = maxOf(highest, it.seq) }
            close?.let { highest = maxOf(highest, it.lastSeq) }
            return highest
        }

    /**
     * Each state's last listed value, in the order the states first appear in the journal.
     */
    val lastListedValues: List<StateEntry>
        get() {
            val values = LinkedHashMap<String, StateEntry>()
            opening.entries.forEach { values[it.name] = it }
            changes.forEach { values[it.name] = StateEntry(it.name, it.value, it.generated) }
            return values.values.toList()
        }

    /**
     * The stamp for this part's native crash log, or null with no values to stamp. Stale names cover each state whose
     * changes the journal may be missing.
     */
    fun crashStamp(): StateLogStamp? {
        val values = lastListedValues
        if (values.isEmpty()) {
            return null
        }
        val names = values.map(StateEntry::name)
        val globalLimitReached = limits.any { it.stateName == null } || close?.globalLimit != null
        val stale = when {
            showsStop || globalLimitReached -> names.toSet()
            else -> {
                val limited = limits.mapNotNullTo(HashSet()) { it.stateName }
                close?.states?.filter { it.ownLimit != null }?.mapTo(limited) { it.name }
                names.filterTo(LinkedHashSet()) { it in limited }
            }
        }
        return StateLogStamp(StateSnapshot(highestSeq, values, 0), stale)
    }
}
