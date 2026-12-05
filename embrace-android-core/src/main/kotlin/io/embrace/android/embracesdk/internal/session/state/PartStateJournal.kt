package io.embrace.android.embracesdk.internal.session.state

import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalContents
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp

/**
 * What the journal of state changes in one stored session part gave, and what the part gets from it as it is
 * delivered. A part lacking a journal, or whose journal went unread, gets nothing from it.
 */
class PartStateJournal internal constructor(
    private val contents: StateJournalContents?,
    private val changeLogBuilder: (sessionPartSpan: Span) -> Span?,
) {

    /**
     * Whether the part has a journal that was read.
     */
    val wasRead: Boolean = contents != null

    /**
     * The process that wrote the journal, or null if the journal names none or was not read.
     */
    val processIdentifier: String? = contents?.processIdentifier

    /**
     * The latest change number known to the journal, or 0 if it knows of none.
     */
    val highestSequence: Long = contents?.highestSequence ?: 0

    /**
     * Each state's last listed value, for a log written about the process that left the journal, or null if the
     * journal lists none.
     */
    fun lastListedValues(): DeadProcessStamp? = contents?.lastListedValues()

    /**
     * The part's record of its changes as a span, or null if the part gets none.
     *
     * @param sessionPartSpan the part's own span, as it is delivered
     */
    fun changeLog(sessionPartSpan: Span): Span? = changeLogBuilder(sessionPartSpan)
}
