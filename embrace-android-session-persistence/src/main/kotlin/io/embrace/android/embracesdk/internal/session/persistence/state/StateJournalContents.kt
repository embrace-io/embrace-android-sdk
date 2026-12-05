package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChangeProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalCloseProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimitProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalOpeningProto
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp

/**
 * What a journal that could be read holds: what its part opened with, the changes it lists, the limits it recorded,
 * and what its part closed with if the process that opened it also closed it.
 *
 * @param showsStop whether the journal itself says its writer stopped while the part ran on
 */
class StateJournalContents internal constructor(
    internal val opening: StateJournalOpeningProto,
    internal val changes: List<StateJournalChangeProto>,
    internal val limits: List<StateJournalLimitProto>,
    internal val close: StateJournalCloseProto?,
    val showsStop: Boolean,
) {

    /**
     * The process that wrote the journal, or null if its opening names none.
     */
    val processIdentifier: String? = opening.process_identifier.takeIf(String::isNotEmpty)

    /**
     * The greatest change number in the journal. Past a limit it is taken from the limit's own record, as the changes
     * a limit kept out are not listed.
     */
    val highestSequence: Long = maxOf(
        opening.sequence,
        changes.lastOrNull()?.sequence ?: 0,
        limits.maxOfOrNull { it.sequence } ?: 0,
        close?.last_sequence ?: 0,
    )

    /**
     * Each state's last listed value, for a log written about the process that left this journal. A state whose
     * listed value is possibly not its final one is marked: one past its own limit, and every state where the limit
     * across states was reached or the journal stopped.
     */
    fun lastListedValues(): DeadProcessStamp? {
        val values = LinkedHashMap<String, StateValue>()
        opening.values.forEach { values[it.name] = StateValue.of(it.text, it.generated) }
        changes.forEach { values[it.name] = StateValue.of(it.text, it.generated) }
        if (values.isEmpty()) {
            return null
        }
        val everyStateStale = showsStop || limits.any { it.name == null }
        val stale = if (everyStateStale) {
            values.keys
        } else {
            limits.mapNotNullTo(LinkedHashSet()) { limit -> limit.name?.takeIf(values::containsKey) }
        }
        return DeadProcessStamp.of(highestSequence, values, stale)
    }
}
