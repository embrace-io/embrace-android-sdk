package io.embrace.android.embracesdk.internal.state.journal

/**
 * Told what became of a record handed to a journal.
 */
fun interface RecordSettlement {

    /**
     * @param written whether the record is in the journal's file
     */
    fun onSettled(written: Boolean)
}
