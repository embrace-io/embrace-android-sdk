package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import java.io.File

/**
 * Appends the records of one session part's state journal to the file in the part's directory.
 *
 * Writes are append-only, one complete record per call, so the file is always a gap-free prefix of what was appended.
 * After any failed append the writer is permanently disabled and, when it can, appends a stop marker that lets a
 * reader distinguish this case from process death.
 *
 * Every call has to come from the one thread that writes the part's files.
 */
class StateJournalWriter(
    private val target: SessionPartWriteTarget,
    private val errorHandler: ErrorHandler,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val openFile: (File) -> StateJournalFile = ::AppendingStateJournalFile,
) : AutoCloseable {

    private var file: StateJournalFile? = null
    private var partDir: File? = null
    private var size = 0L

    /**
     * Whether the writer has stopped. Once it has, every record is refused.
     */
    @Volatile
    var stopped: Boolean = false
        private set

    /**
     * Appends [record], and returns whether it is now in the file.
     */
    fun append(record: StateJournalRecord): Boolean {
        if (stopped) {
            return false
        }
        val frame = try {
            Frame(record)
        } catch (exc: Throwable) {
            // encoding failures are handled like write failures
            track(exc)
            stop(sayStopped = size > 0)
            return false
        }
        return if (size == 0L) begin(frame) else add(frame)
    }

    /**
     * Releases the file. The journal is left as it is.
     */
    override fun close() {
        file?.let { open ->
            file = null
            try {
                open.close()
            } catch (exc: Throwable) {
                track(exc)
            }
        }
    }

    /**
     * Writes the header and the first record in one append. On failure the file is truncated to empty, which a reader
     * treats the same as a missing file.
     */
    private fun begin(frame: Frame): Boolean {
        val bytes = HEADER + frame.bytes
        val open = if (fits(frame, bytes.size.toLong())) open() else null
        if (open == null) {
            stop(sayStopped = false)
            return false
        }
        return try {
            open.append(bytes)
            written(bytes)
            true
        } catch (exc: Throwable) {
            track(exc)
            cutBack(open)
            stop(sayStopped = false)
            false
        }
    }

    private fun add(frame: Frame): Boolean {
        val open = file
        if (open == null || !fits(frame, size + frame.bytes.size)) {
            stop(sayStopped = true)
            return false
        }
        return try {
            open.append(frame.bytes)
            written(frame.bytes)
            true
        } catch (exc: Throwable) {
            track(exc)
            // a write that failed part way may have left the start of a record, which would make every later record unreadable
            stop(sayStopped = cutBack(open))
            false
        }
    }

    /**
     * Whether a record of [frame] can be appended and still leave room to say that the writer stopped.
     */
    private fun fits(frame: Frame, sizeAfter: Long): Boolean =
        frame.recordSize <= maxRecordBytes && sizeAfter + STOP_FRAME.size <= maxBytes

    private fun stop(sayStopped: Boolean) {
        stopped = true
        val open = file
        if (sayStopped && open != null) {
            try {
                open.append(STOP_FRAME)
                written(STOP_FRAME)
            } catch (exc: Throwable) {
                track(exc)
            }
        }
        close()
    }

    /**
     * Truncates the file to the last complete record. Returns false if truncation failed.
     */
    private fun cutBack(open: StateJournalFile): Boolean = try {
        open.truncate(size)
        true
    } catch (exc: Throwable) {
        track(exc)
        false
    }

    private fun open(): StateJournalFile? {
        val directory = target.directory ?: return null
        // a missing directory is already reported by the other session part writers, so it is not reported again
        val dir = target.existingPartDir(directory) ?: return null
        return try {
            openFile(File(dir, StateJournalFormat.FILE_NAME)).also {
                file = it
                partDir = dir
            }
        } catch (exc: Throwable) {
            track(exc)
            null
        }
    }

    private fun written(bytes: ByteArray) {
        size += bytes.size
        target.counters.recordWrite(bytes.size.toLong())
    }

    private fun track(exc: Throwable) {
        // a part whose directory is gone fails every write to it, and its other writers already report that
        if (partDir?.isDirectory != false) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
        }
    }

    /**
     * A record as it is appended: its bytes with the framing around them, and the size of the record alone, which is
     * what the limit on one record is measured against when the file is read back.
     */
    private class Frame(record: StateJournalRecord) {
        private val proto = record.toProto()
        val recordSize: Int = StateRecordProto.ADAPTER.encodedSize(proto)
        val bytes: ByteArray = StateJournalProto.ADAPTER.encode(StateJournalProto(records = listOf(proto)))
    }

    private companion object {
        val HEADER: ByteArray = StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = StateJournalFormat.VERSION))
        val STOP_FRAME: ByteArray = Frame(StateJournalRecord.Stop).bytes
    }
}
