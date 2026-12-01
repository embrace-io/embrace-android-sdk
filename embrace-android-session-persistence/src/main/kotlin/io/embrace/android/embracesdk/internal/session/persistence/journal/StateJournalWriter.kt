package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord

/**
 * Encodes [StateJournalRecord]s as frames and appends them to [storage]. Not thread-safe.
 *
 * After the first failed append the writer is closed for good: [append] returns false from then on, even for a record that
 * would fit. That keeps the file a gap-free prefix of what was offered. A stop frame is added when the file still takes one.
 */
class StateJournalWriter(
    private val storage: StateJournalStorage,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val onBytesWritten: (bytes: Long) -> Unit = {},
    private val onFailure: (Throwable) -> Unit = {},
) : AutoCloseable {

    private var size = 0L
    private var stage = Stage.UNOPENED

    /**
     * Whether a record could not be appended, after which nothing more is.
     */
    val stopped: Boolean
        get() = stage == Stage.STOPPED

    /**
     * Appends [record] and returns whether it is now in the file.
     */
    fun append(record: StateJournalRecord): Boolean {
        if (stopped) {
            return false
        }
        val entry = try {
            record.toEntry()
        } catch (failure: Throwable) {
            onFailure(failure)
            stop(mark = stage == Stage.OPENED)
            return false
        }
        val written = if (stage == Stage.OPENED) appendEntry(entry) else appendOpening(record, entry)
        if (written && record is StateJournalRecord.Close) {
            close()
        }
        return written
    }

    override fun close() {
        try {
            storage.close()
        } catch (failure: Throwable) {
            onFailure(failure)
        }
    }

    private fun appendOpening(record: StateJournalRecord, entry: StateJournalEntry): Boolean {
        if (record !is StateJournalRecord.Open || StateJournalEntry.ADAPTER.encodedSize(entry) > maxRecordBytes) {
            stop(mark = false)
            return false
        }
        val bytes = StateJournalFormat.HEADER + entry.toFrame()
        return try {
            storage.append(bytes)
            size = bytes.size.toLong()
            stage = Stage.OPENED
            onBytesWritten(size)
            true
        } catch (failure: Throwable) {
            onFailure(failure)
            try {
                storage.truncate(0)
            } catch (_: Throwable) {
                // what is left is shorter than one whole record, which reads as no journal at all
            }
            stop(mark = false)
            false
        }
    }

    private fun appendEntry(entry: StateJournalEntry): Boolean {
        val frame = entry.toFrame()
        val tooLarge = StateJournalEntry.ADAPTER.encodedSize(entry) > maxRecordBytes
        if (tooLarge || size + frame.size > maxBytes - StateJournalFormat.STOP_FRAME.size) {
            stop(mark = true)
            return false
        }
        return try {
            storage.append(frame)
            size += frame.size
            onBytesWritten(frame.size.toLong())
            true
        } catch (failure: Throwable) {
            onFailure(failure)
            val truncated = try {
                storage.truncate(size)
                true
            } catch (_: Throwable) {
                false
            }
            stop(mark = truncated)
            false
        }
    }

    private fun stop(mark: Boolean) {
        stage = Stage.STOPPED
        if (mark) {
            try {
                storage.append(StateJournalFormat.STOP_FRAME)
                size += StateJournalFormat.STOP_FRAME.size
            } catch (_: Throwable) {
                // the file then ends as one cut off by the process dying would
            }
        }
        close()
    }

    private enum class Stage {
        UNOPENED,
        OPENED,
        STOPPED,
    }
}
