package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * What reading a session part's journal gave.
 */
sealed class JournalReadOutcome {

    /**
     * Treated as no journal at all (missing, empty, version only, or truncated before the first record completes), which is what a
     * kill during journal creation produces. Not counted.
     */
    object Absent : JournalReadOutcome()

    /**
     * A journal file exists but cannot be used because of [reason]; it is skipped and counted.
     */
    class Unusable(val reason: Reason) : JournalReadOutcome()

    /**
     * A journal that reads.
     */
    class Readable(val journal: ReadJournal) : JournalReadOutcome()

    /**
     * Reason an existing journal is unreadable.
     */
    enum class Reason {
        READ_FAILED,
        NO_VERSION,
        UNSUPPORTED_VERSION,
        NOT_OPENING,
        UNDECODABLE_FIRST_RECORD,
    }
}
