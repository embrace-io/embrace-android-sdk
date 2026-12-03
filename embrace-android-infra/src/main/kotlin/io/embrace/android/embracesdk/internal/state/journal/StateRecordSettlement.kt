package io.embrace.android.embracesdk.internal.state.journal

/**
 * Told what became of a record that was handed to a journal, once that is known.
 */
fun interface StateRecordSettlement {

    /**
     * [written] is true once the record is in the journal's file, and false if it never will be.
     */
    fun settle(written: Boolean)
}
