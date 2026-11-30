package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal const val OVERSIZED_STATE_JOURNAL_ENTRY_MSG = "State journal entry exceeds the maximum size"

/**
 * Appends the entries of one session part's state journal to a file in that part's directory.
 *
 * The file is only ever added to, so an entry costs the same to write however many came before it. What is on disk is always
 * an unbroken run of the entries handed over, from the first: the first entry that cannot be written stops the journal, and
 * nothing is written after it except a marker saying that it stopped.
 *
 * Every call must be made from the one thread that writes session part files.
 */
class StateJournalWriter(
    private val target: SessionPartWriteTarget,
    private val errorHandler: ErrorHandler,
    private val progress: StateJournalProgress,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,

    /**
     * Called each time [progress] moves on, whether an entry reached the disk or the journal stopped.
     */
    private val onProgress: () -> Unit = {},

    /**
     * Called once if the journal stops being written before it is ended.
     */
    private val onStopped: () -> Unit = {},
) {

    /**
     * Opens the file the journal is appended to. Replaced only by tests that need a write to fail part way.
     */
    internal var fileOpener: (File, FileWriteCounters) -> StateJournalFile = ::AppendOnlyJournalFile

    private var file: StateJournalFile? = null
    private var stopSettled = false

    /**
     * Appends [record], the entry numbered [ordinal] in this journal, unless the journal has stopped.
     */
    fun write(ordinal: Int, record: StateJournalRecord) {
        if (progress.stopped) {
            return
        }
        SystemTrace.trace("mf-write-state-journal") {
            val written = try {
                append(frameOf(record.toEntry()))
            } catch (exc: Throwable) {
                // whatever failed did so ahead of the entry's bytes, so a file with content still ends on a whole entry
                stop(markOnDisk = holdsEntries())
                target.reportWriteFailure(exc, ::trackFailure)
                false
            }
            if (written) {
                progress.writtenOrdinal = ordinal
                notifyProgress()
            }
        }
    }

    /**
     * Releases the file held open for the journal.
     */
    fun close() {
        val open = file ?: return
        file = null
        try {
            open.close()
        } catch (exc: Throwable) {
            trackFailure(exc)
        }
    }

    private fun append(frame: ByteArray): Boolean {
        if (frame.size > maxRecordBytes) {
            trackFailure(IOException(OVERSIZED_STATE_JOURNAL_ENTRY_MSG))
            stop(markOnDisk = file != null)
            return false
        }
        val journal = openFile()
        if (journal == null) {
            stop(markOnDisk = false)
            return false
        }
        val header = if (journal.size == 0L) STATE_JOURNAL_VERSION_HEADER else NO_BYTES

        // room is always kept for the marker that says the journal stopped
        if (journal.size + header.size + frame.size > maxBytes - STATE_JOURNAL_STOP_FRAME.size) {
            trackFailure(IOException(OVERSIZED_PART_FILE_MSG))
            stop(markOnDisk = journal.size > 0L)
            return false
        }
        val wholeEntriesEnd = journal.size
        try {
            journal.append(if (header.isEmpty()) frame else header + frame)
        } catch (exc: Throwable) {
            // whatever kind of failure it was, part of the entry may have landed, so the file is shortened to end on its last
            // whole entry before it is marked
            val cutBack = try {
                journal.cutBackTo(wholeEntriesEnd)
                true
            } catch (cutFailure: Throwable) {
                false
            }
            stop(markOnDisk = cutBack && wholeEntriesEnd > 0L)
            target.reportWriteFailure(exc, ::trackFailure)
            return false
        }
        return true
    }

    private fun holdsEntries(): Boolean = try {
        (file?.size ?: 0L) > 0L
    } catch (exc: Throwable) {
        false
    }

    private fun stop(markOnDisk: Boolean) {
        // settled a single time, so that a second failure while handling the first can never add to the file
        if (stopSettled) {
            return
        }
        stopSettled = true
        if (markOnDisk) {
            try {
                file?.append(STATE_JOURNAL_STOP_FRAME)
            } catch (exc: Throwable) {
                // the journal then looks like one that a dying process cut short
            }
        }
        if (progress.markStopped()) {
            errorHandler.guardStopped(onStopped)
        }
        notifyProgress()
    }

    private fun notifyProgress() {
        errorHandler.guardStopped(onProgress)
    }

    private fun ErrorHandler.guardStopped(action: () -> Unit) {
        try {
            action()
        } catch (exc: Throwable) {
            trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
        }
    }

    private fun openFile(): StateJournalFile? {
        file?.let { return it }
        val directory = target.directory ?: return null
        val partDir = target.partDir(directory, ::trackFailure) ?: return null
        return fileOpener(File(partDir, STATE_JOURNAL_FILE_NAME), target.counters).also { file = it }
    }

    private fun trackFailure(exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
    }

    private companion object {
        val NO_BYTES = ByteArray(0)
    }
}

/**
 * The file a journal is appended to.
 */
internal interface StateJournalFile {

    /** How many bytes the file holds. */
    val size: Long

    /** Adds [bytes] to the end of the file. */
    fun append(bytes: ByteArray)

    /** Shortens the file to [length] bytes, dropping whatever follows. */
    fun cutBackTo(length: Long)

    fun close()
}

/**
 * Append-only handle on a journal file that stays open between writes. Existing content is never touched.
 */
private class AppendOnlyJournalFile(
    private val file: File,
    private val counters: FileWriteCounters,
) : StateJournalFile {

    private var stream: FileOutputStream? = null

    override var size: Long = file.length()
        private set

    override fun append(bytes: ByteArray) {
        open().write(bytes)
        size += bytes.size
        counters.recordWrite(bytes.size.toLong())
    }

    override fun cutBackTo(length: Long) {
        open().channel.truncate(length)
        size = length
    }

    override fun close() {
        stream?.close()
        stream = null
    }

    private fun open(): FileOutputStream = stream ?: FileOutputStream(file, true).also { stream = it }
}
