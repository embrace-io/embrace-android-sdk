package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.journal.StateJournal

/**
 * Numbers every change of every state under one lock, holds the current snapshot and the recent ones, and hands each change to the
 * open session part's journal and to the replay for an app's own exporters.
 */
interface StateRecorder : StateSnapshotSource {

    /**
     * The declaration the recorder accepted for [name], or null if none was.
     */
    fun declaration(name: String): StateDeclaration?

    /**
     * Closes the open journal, if there is one, and opens [next], if it is not null, in one step under the recorder's lock. A part
     * that directly follows another switches from one journal to the next. Where no part follows, [next] is null.
     */
    fun switchJournal(next: StateJournal?, partStartTimeMs: Long)
}
