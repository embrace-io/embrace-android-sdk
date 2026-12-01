package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hears whether a record handed to a journal was appended.
 */
interface AppendCallback {
    fun onAppended()
    fun onDropped()
}

/**
 * Where the recorder hands the records of one session part's journal.
 */
interface StateJournalSink {

    /**
     * Hands [record] over, to be appended after every record handed over before it, and tells [callback] once whether
     * it was. Returns false, having told [callback], if the journal had stopped or could not hand the record to its
     * worker, which stops it. Never throws.
     */
    fun append(record: JournalRecord, callback: AppendCallback? = null): Boolean

    /**
     * Called on the worker when the journal stops for a reason found there, such as a write that fails.
     */
    var stopListener: (() -> Unit)?
}

/**
 * Appends a session part's journal to [STATE_JOURNAL_FILE_NAME] in the part's directory, on [worker], one record at a
 * time and in the order records were handed over.
 *
 * The file always holds a contiguous prefix of the records submitted. On the first append failure the writer rejects
 * all later records, truncates any partial write, and then appends [JournalRecord.Stop], for which it keeps room
 * under [maxFileBytes]. If the first record cannot be appended, nothing is written.
 */
class StateJournalWriter(
    private val target: SessionPartWriteTarget,
    private val worker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val maxFileBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val writeBytes: (FileOutputStream, ByteArray) -> Unit = { out, bytes -> out.write(bytes) },
    private val encode: (JournalRecord) -> ByteArray = JournalCodec::encode,
) : StateJournalSink {

    private class Pending(val record: JournalRecord, val callback: AppendCallback?)

    private val queue = ConcurrentLinkedQueue<Pending>()
    private val drainScheduled = AtomicBoolean(false)

    @Volatile
    private var stopped = false

    @Volatile
    override var stopListener: (() -> Unit)? = null

    // touched only on the worker
    private var stream: FileOutputStream? = null
    private var size = 0L

    /**
     * Whether the journal has stopped taking records.
     */
    val isStopped: Boolean
        get() = stopped

    private val drainTask = Runnable { drain() }

    override fun append(record: JournalRecord, callback: AppendCallback?): Boolean {
        if (stopped) {
            callback?.onDropped()
            return false
        }
        queue.offer(Pending(record, callback))
        if (drainScheduled.compareAndSet(false, true)) {
            // a shut down worker may return an already cancelled future instead of throwing
            val handedOver = try {
                !worker.submit(drainTask).isCancelled
            } catch (ignored: Throwable) {
                false
            }
            if (!handedOver) {
                stopped = true
                dropQueued()
                return false
            }
        }
        return true
    }

    /**
     * Releases the file. Must run on the worker, after the last record the part will have.
     */
    fun close() {
        try {
            stream?.close()
        } catch (ignored: Throwable) {
        }
        stream = null
    }

    private fun drain() {
        drainScheduled.set(false)
        while (true) {
            val pending = queue.poll() ?: return
            val appended = !stopped && errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail, false) {
                write(pending.record)
            }
            if (appended) {
                pending.callback?.onAppended()
            } else {
                pending.callback?.onDropped()
                if (!stopped) {
                    stopWriting(appendStop = false)
                }
            }
        }
    }

    private fun write(record: JournalRecord): Boolean {
        // a record that cannot be encoded is handled like a write that failed before any of its bytes reached the file
        val bytes = try {
            encode(record)
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            stopWriting(appendStop = true)
            return false
        }
        val header = if (size == 0L) JournalCodec.HEADER else EMPTY
        val payloadSize = bytes.size - JournalCodec.LENGTH_BYTES
        if (payloadSize > maxRecordBytes || size + header.size + bytes.size + JournalCodec.STOP_RECORD_SIZE > maxFileBytes) {
            stopWriting(appendStop = true)
            return false
        }
        val out = openStream() ?: run {
            stopWriting(appendStop = false)
            return false
        }
        val before = size
        return try {
            writeBytes(out, header + bytes)
            size = before + header.size + bytes.size
            true
        } catch (exc: Throwable) {
            target.reportWriteFailure(exc) { errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, it) }
            if (cutBackTo(out, before)) {
                stopWriting(appendStop = true)
            } else {
                stopWriting(appendStop = false)
            }
            false
        }
    }

    /**
     * Marks the journal as stopped and, if [appendStop] and a whole record is already on disk, appends the stop record.
     */
    private fun stopWriting(appendStop: Boolean) {
        if (stopped) {
            return
        }
        stopped = true
        if (appendStop && size > 0) {
            stream?.let { out ->
                val before = size
                try {
                    writeBytes(out, JournalCodec.encode(JournalRecord.Stop))
                    size = before + JournalCodec.STOP_RECORD_SIZE
                } catch (ignored: Throwable) {
                    cutBackTo(out, before)
                }
            }
        }
        dropQueued()
        stopListener?.let { listener ->
            errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail) { listener() }
        }
    }

    private fun dropQueued() {
        while (true) {
            val pending = queue.poll() ?: return
            pending.callback?.onDropped()
        }
    }

    private fun cutBackTo(out: FileOutputStream, length: Long): Boolean = try {
        out.channel.truncate(length)
        size = length
        true
    } catch (ignored: Throwable) {
        false
    }

    private fun openStream(): FileOutputStream? {
        stream?.let { return it }
        val directory = target.directory ?: return null
        val partDir = target.partDir(directory) { errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, it) }
            ?: return null
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)
        size = file.length()
        return FileOutputStream(file, true).also { stream = it }
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
