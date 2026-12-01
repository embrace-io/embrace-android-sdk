package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChange
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalClose
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimit
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalOpen
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * Every record that could be read, from the first one on with none missing in between.
 */
class StateJournalContents internal constructor(
    internal val open: StateJournalOpen,
    internal val changes: List<StateJournalChange>,
    internal val limits: List<StateJournalLimit>,
    internal val close: StateJournalClose?,

    /**
     * Whether the file itself shows that writing ended before the part did.
     */
    val stopped: Boolean,

    /**
     * What ended the read early at a complete frame, if anything did: a frame that fails to parse, has an unknown tag or
     * no known entry, or exceeds a size limit.
     */
    val failure: Throwable?,
) : ReadStateJournal() {

    /**
     * Whether the part's end was written.
     */
    val closed: Boolean
        get() = close != null

    /**
     * The highest change number the journal knows of, listed or not.
     */
    val highestSequence: Long
        get() {
            var highest = open.sequence
            changes.lastOrNull()?.let { highest = maxOf(highest, it.sequence) }
            for (limit in limits) {
                highest = maxOf(highest, limit.sequence)
            }
            close?.let { highest = maxOf(highest, it.last_sequence) }
            return highest
        }

    /**
     * Each state's value after the last change the journal lists, numbered with [highestSequence].
     */
    fun lastListedValues(): StateSnapshot {
        val values = LinkedHashMap<String, StateValue>()
        for (value in open.values) {
            values[value.name] = StateValue.of(value.text, value.generated)
        }
        for (change in changes) {
            values[change.name] = StateValue.of(change.text, change.generated)
        }
        return StateSnapshot.of(highestSequence, values.keys.toList(), values.values.toList())
    }

    /**
     * Names of states to flag as stale: every state in the file when [stopped] or when the global limit was hit, and
     * otherwise the states that have a limit record of their own.
     */
    fun possiblyStaleStates(): Set<String> {
        val named = LinkedHashSet<String>()
        open.values.mapTo(named) { it.name }
        changes.mapTo(named) { it.name }
        if (stopped || limits.any { it.name == null }) {
            return named
        }
        return limits.mapNotNullTo(LinkedHashSet()) { it.name }
    }
}
