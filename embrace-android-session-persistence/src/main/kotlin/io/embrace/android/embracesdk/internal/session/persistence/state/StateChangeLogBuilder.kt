package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.payload.Span

/**
 * Makes a session part's record of its state changes, as one span, from what the part's journal holds.
 */
interface StateChangeLogBuilder {

    /**
     * @param sessionPartSpan the part's own span, the source of the change log's ids and times
     * @return the span, or null if the part's span lacks a part id or a start time
     */
    fun build(contents: StateJournalContents, sessionPartSpan: Span): Span?

    /**
     * Whether [sessionPartSpan] holds what a change log takes from it: a part id, and when the part started.
     */
    fun canBuildFor(sessionPartSpan: Span): Boolean
}
