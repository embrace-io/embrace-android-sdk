package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * The records a journal that reads holds, as the reader kept them.
 *
 * [showsStopped] is true for a trailing stop record or an I/O failure after the opening; [failedPartWay] is true only for the latter,
 * which is also counted as unread.
 */
class ReadJournal(
    val opening: JournalRecord.Opening,
    val changes: List<JournalRecord.Change>,
    val limits: List<JournalRecord.Limit>,
    val close: JournalRecord.Close?,
    val showsStopped: Boolean,
    val failedPartWay: Boolean,
)
