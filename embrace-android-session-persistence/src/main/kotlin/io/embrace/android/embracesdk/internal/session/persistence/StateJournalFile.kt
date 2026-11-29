package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.JournalRecord
import java.io.File
import java.io.FileOutputStream

/**
 * A session part's state journal file. Append-only, written by a single worker.
 *
 * The file always holds a prefix of the records handed to it, with nothing missing from the middle: the writer stops at the first
 * record it cannot append, refuses every later one, and appends a stop record, for which it reserves room under the size limit.
 * A completed write survives the process dying. The file is not synced.
 */
class StateJournalFile internal constructor(
    fileProvider: () -> File,
    private val maxFileBytes: Long,
    private val maxRecordBytes: Long,
) {
    internal constructor(
        file: File,
        maxFileBytes: Long,
        maxRecordBytes: Long,
    ) : this({ file }, maxFileBytes, maxRecordBytes)

    constructor(partDir: File) : this(File(partDir, STATE_JOURNAL_FILE_NAME), MAX_PART_FILE_BYTES, MAX_RECORD_BYTES)

    /**
     * Writes to the file in the part directory returned by [partDirProvider], which is resolved on the first write, on the worker.
     */
    constructor(partDirProvider: () -> File) : this(
        { File(partDirProvider(), STATE_JOURNAL_FILE_NAME) },
        MAX_PART_FILE_BYTES,
        MAX_RECORD_BYTES,
    )

    private val file: File by lazy(fileProvider)

    private var stream: FileOutputStream? = null
    private var size = 0L

    /**
     * True once the writer has stopped writing to this journal.
     */
    var stopped: Boolean = false
        private set

    /**
     * Appends [record], returning whether it was appended. Once a record is refused, every later one is refused too.
     */
    fun append(record: JournalRecord): Boolean {
        if (stopped) {
            return false
        }
        val bytes = try {
            encodeFramed(record.toProto())
        } catch (ignored: Exception) {
            stop()
            return false
        }
        val prefix = if (size == 0L) encodeFramed(headerRecord) else EMPTY
        if (bytes.size > maxRecordBytes || size + prefix.size + bytes.size + STOP_RESERVE > maxFileBytes) {
            stop()
            return false
        }
        return try {
            write(prefix)
            write(bytes)
            true
        } catch (ignored: Exception) {
            stop()
            false
        }
    }

    fun close() {
        try {
            stream?.close()
        } catch (ignored: Exception) {
        }
        stream = null
    }

    private fun stop() {
        stopped = true
        try {
            if (size > 0) {
                write(STOP_BYTES)
            }
        } catch (ignored: Exception) {
            // the stop record itself can fail to write
        }
    }

    private fun write(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val out = stream ?: FileOutputStream(file, true).also { stream = it }
        out.write(bytes)
        size += bytes.size
    }

    private companion object {
        val EMPTY = ByteArray(0)
        val STOP_BYTES: ByteArray = encodeFramed(stopRecord)

        /** Space reserved under the size limit so a stop record always fits. */
        val STOP_RESERVE: Int = STOP_BYTES.size
    }
}
