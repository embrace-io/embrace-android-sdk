package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * The usable prefix of a session part's journal: its [opening], the [changes] and [limits] that follow, and its [close]
 * where one was reached.
 *
 * [showsStop] separates a journal that ended early while its process kept running (stop marker, corruption or a
 * sequence that did not increase) from one that simply ends, as a kill leaves it.
 */
class StateJournalContents(
    val opening: StateJournalRecord.Opening,
    val changes: List<StateJournalRecord.Change>,
    val limits: List<StateJournalRecord.Limit>,
    val close: StateJournalRecord.Close?,
    val showsStop: Boolean,
) {

    /** Whether the end of the part was not recorded. */
    val cutShort: Boolean
        get() = close == null

    /**
     * The highest sequence number the journal holds: of its opening, its last listed change, the first change each limit
     * refused, and its close.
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
