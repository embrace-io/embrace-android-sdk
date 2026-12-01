package io.embrace.android.embracesdk.internal.state.journal

/**
 * Told what became of a record that was handed over for writing.
 */
fun interface StateRecordListener {

    /**
     * Called once, with whether the record reached the file.
     */
    fun onResolved(written: Boolean)
}
