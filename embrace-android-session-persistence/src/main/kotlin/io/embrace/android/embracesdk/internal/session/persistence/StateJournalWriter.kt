package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal const val STATE_JOURNAL_STOPPED_MSG = "State journal stopped before the end of its session part"

/**
 * Appends one session part's state journal to the file the part's directory holds for it.
 *
 * The file is append-only, so each write costs the same regardless of the journal's size, and the contents are always a
 * gap-free prefix of the records submitted: at the first record that cannot be appended the writer goes quiet, rejects
 * all later records, and marks this with a final stop record, for which it reserves space.
 *
 * Every call must come from the one thread that writes the session part's files.
 */
class StateJournalWriter(
    private val target: SessionPartWriteTarget,
    private val errorHandler: ErrorHandler,
    val progress: StateJournalProgress = StateJournalProgress(),
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val onStopped: () -> Unit = {},
) {

    private var stream: FileOutputStream? = null
    private var size = 0L

    /**
     * Appends [records] in order, leaving everything already written in place.
     */
    fun write(records: List<StateJournalRecord>) {
        if (progress.stopped || records.isEmpty()) {
            return
        }
        SystemTrace.trace("mf-write-state-journal") {
            try {
                for (record in records) {
                    if (!append(record)) {
                        stop(null)
                        break
                    }
                    progress.appended += 1
                }
            } catch (exc: Throwable) {
                stop(exc)
            }
        }
    }

    /**
     * Releases the file held open for the journal.
     */
    fun close() {
        val open = stream ?: return
        stream = null
        errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail, open::close)
    }

    /**
     * Appends [record], or returns false if the journal cannot take it: it is too large by itself, or it would leave no
     * room for the record that says the writer stopped.
     */
    private fun append(record: StateJournalRecord): Boolean {
        val open = open() ?: return false
        val header = if (size == 0L) STATE_JOURNAL_VERSION_HEADER else NO_BYTES
        val entry = record.toEntryBytes()
        if (entry.size > maxRecordBytes || size + header.size + entry.size > maxBytes - STATE_JOURNAL_STOP_ENTRY.size) {
            return false
        }
        val bytes = if (header.isEmpty()) entry else header + entry
        open.write(bytes)
        size += bytes.size
        target.counters.recordWrite(bytes.size.toLong())
        return true
    }

    /**
     * Stops writing this journal for good, and says so in the file where that can still be written.
     */
    private fun stop(cause: Throwable?) {
        progress.stopped = true
        try {
            open()?.let { open ->
                val header = if (size == 0L) STATE_JOURNAL_VERSION_HEADER else NO_BYTES
                open.write(header + STATE_JOURNAL_STOP_ENTRY)
            }
        } catch (ignored: Throwable) {
            // the failure that stopped the journal can refuse this record too, which then reads as a journal a kill cut short
        }
        close()
        if (!target.failed) {
            // a part folder that has gone was already reported when it was found missing
            target.reportWriteFailure(cause ?: IOException(STATE_JOURNAL_STOPPED_MSG), ::trackFailure)
        }
        errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail, onStopped)
    }

    private fun open(): FileOutputStream? {
        stream?.let { return it }
        val directory = target.directory ?: return null
        val partDir = target.partDir(directory, ::trackFailure) ?: return null
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)
        size = file.length()
        return FileOutputStream(file, true).also { stream = it }
    }

    private fun trackFailure(exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
    }

    private companion object {
        val NO_BYTES = ByteArray(0)
    }
}
