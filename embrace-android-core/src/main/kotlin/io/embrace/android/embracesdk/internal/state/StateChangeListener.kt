package io.embrace.android.embracesdk.internal.state

/**
 * Told of what a session part's journal is handed, in the order it is handed, so that each can be told again elsewhere
 * once it is on the device.
 *
 * Both functions are called while the recorder holds its lock, so an implementation must do nothing but insert into a
 * queue.
 */
interface StateChangeListener {

    /**
     * A journal opened for a session part that started at [startTimeMs] with every state as [snapshot] has it. [ordinal]
     * is the place of what the part opens with among the records handed to [progress]'s journal, counted from 1.
     */
    fun onPartOpened(progress: StateJournalProgress, ordinal: Int, startTimeMs: Long, snapshot: StateSnapshot)

    /**
     * [change] was handed to a journal as its [ordinal]th record. [snapshot] is every state's value once the change is
     * applied, and [previous] the value the state held before it, or null for the state's first value.
     */
    fun onChange(
        progress: StateJournalProgress,
        ordinal: Int,
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateValue?,
    )
}
