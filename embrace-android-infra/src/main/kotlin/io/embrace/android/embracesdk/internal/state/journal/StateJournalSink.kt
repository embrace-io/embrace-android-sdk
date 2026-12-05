package io.embrace.android.embracesdk.internal.state.journal

/**
 * Per-session-part journal sink handed to the recorder while a session part is active.
 * None of the enqueue methods may throw; a failed hand-over or pre-flight rejection marks the sink
 * stopped and returns null.
 */
interface StateJournalSink {

    val isStopped: Boolean

    fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle?

    fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle?

    fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle?

    fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle?

    fun closeFile()
}
