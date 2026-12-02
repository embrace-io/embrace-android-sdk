package io.embrace.android.embracesdk.internal.state.journal

/**
 * What became of handing a record to a journal's writer.
 */
enum class HandOverResult {
    /** The record is queued for the writer. */
    HANDED_OVER,

    /** The record could not be handed over, and the journal stopped with it. This is returned once for a journal. */
    STOPPED_NOW,

    /** The journal had already stopped, so the record was refused. */
    REFUSED,
}
