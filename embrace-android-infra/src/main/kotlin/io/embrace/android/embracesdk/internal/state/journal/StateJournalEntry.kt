package io.embrace.android.embracesdk.internal.state.journal

/**
 * What a journal is handed: a record, and whatever waits to learn whether that record reached the file. A journal settles every
 * entry it is handed exactly once, as written or as dropped, though an entry whose hand-over failed may be settled later by a
 * write already under way.
 */
interface StateJournalEntry {

    val record: StateJournalRecord

    /**
     * Called once, on whichever thread settles the entry. [written] says whether [record] was appended.
     */
    fun settle(written: Boolean)
}
