package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * What reading a session part's state journal gave.
 */
sealed class ReadStateJournal {

    /**
     * There is no journal: no file, or one that ends before its first record does.
     */
    object Absent : ReadStateJournal()

    /**
     * There is a file, and it cannot be used as a journal. [undecodedRecord] is set when the reason is a first frame that is
     * complete and fails to parse, which callers report separately from the file being unusable.
     */
    class Unusable(val cause: Throwable?, val undecodedRecord: Throwable? = null) : ReadStateJournal()
}
