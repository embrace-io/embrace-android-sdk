package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Appends one session part's journal records to its file, in the order they were handed over, on a single [worker].
 *
 * [handOver] only queues; every byte is written on the worker. Once the writer gives up on the part it refuses every later
 * record, so the file always holds an unbroken prefix of what was handed over.
 *
 * @param fileSource the journal's file, or null if the part's directory cannot be resolved
 * @param onProgress called after records were appended or the writer gave up: on the worker, or, when a hand-over is
 * refused, on the handing thread under the recorder's lock, so it must only schedule work
 */
class JournalWriter(
    private val fileSource: () -> File?,
    private val worker: BackgroundWorker,
    private val counter: StateCounter,
    private val errorHandler: ErrorHandler,
    private val onProgress: (JournalWriter) -> Unit = {},
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val maxRecordBytes: Int = MAX_RECORD_BYTES,
    private val streams: JournalStreams = JournalStreams.Files,
) {

    private class Pending(val ordinal: Long, val record: JournalRecord)

    private val queue = ConcurrentLinkedQueue<Pending>()
    private val drainScheduled = AtomicBoolean(false)
    private val stopCounted = AtomicBoolean(false)

    private val runLock = Any()

    // guarded by runLock
    private var draining = false

    /** Set once nothing more may be handed over. Read by the recorder before it hands a record. */
    @Volatile
    var refusing: Boolean = false
        private set

    /** The ordinal of the last record known to be in the file. */
    @Volatile
    var appendedOrdinal: Long = 0
        private set

    /** Set when the writer stopped writing this part on the worker. Records after the last appended will never be written. */
    @Volatile
    var stopped: Boolean = false
        private set

    // guarded by the recorder's lock: only the recorder hands records over
    private var handedOrdinal: Long = 0

    // worker-only state
    private var out: OutputStream? = null
    private var file: File? = null
    private var bytesWritten: Long = 0
    private var started = false
    private var writeStopped = false

    /**
     * Queues [record] for the worker and returns its ordinal, or 0 if the writer no longer takes records. Never blocks and never
     * throws.
     */
    fun handOver(record: JournalRecord): Long {
        if (refusing) {
            return 0
        }
        val ordinal = ++handedOrdinal
        queue.add(Pending(ordinal, record))
        if (drainScheduled.compareAndSet(false, true)) {
            val handedOff = try {
                !worker.submit(::drain).isCancelled
            } catch (ignored: Throwable) {
                false
            }
            if (!handedOff) {
                onHandOffFailed()
            }
        }
        return ordinal
    }

    /**
     * Nothing more is handed over. A drain already running may still append what it finds queued, and ends the journal when
     * it finishes; with none running, the journal ends now, so nothing waits for records that will never be written.
     */
    private fun onHandOffFailed() {
        refusing = true
        countStop()
        val endedNow = synchronized(runLock) {
            if (draining) {
                false
            } else {
                stopped = true
                true
            }
        }
        if (endedNow) {
            notifyProgress()
        }
    }

    private fun drain() {
        synchronized(runLock) { draining = true }
        var progressed = false
        try {
            drainScheduled.set(false)
            var next = queue.poll()
            while (next != null) {
                // once stopped, what is still queued for the part is dropped
                if (!writeStopped) {
                    write(next)
                    progressed = true
                }
                next = queue.poll()
            }
        } finally {
            val endedNow = finishDrain()
            if (progressed || endedNow) {
                notifyProgress()
            }
        }
    }

    /**
     * Ends a drain. Returns true when the journal ended here because a hand-over was refused while the drain ran.
     */
    private fun finishDrain(): Boolean =
        synchronized(runLock) {
            draining = false
            // a hand-over refused while this drain ran: whatever it did not append never will be
            if (refusing && !stopped) {
                stopped = true
                true
            } else {
                false
            }
        }

    private fun notifyProgress() {
        try {
            onProgress(this)
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateRecorderFail, exc)
        }
    }

    private fun write(pending: Pending) {
        val record = pending.record
        val opening = !started
        val bytes = try {
            JournalCodec.encode(record)
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            if (opening) stopQuietly(cutTo = 0) else stopWithRecord(cutTo = bytesWritten)
            return
        }
        if (opening) {
            writeOpening(pending.ordinal, bytes)
            return
        }
        if (bytes.size > maxRecordBytes || bytesWritten + bytes.size + JournalCodec.STOP_RECORD_SIZE > maxFileBytes) {
            stopWithRecord(cutTo = bytesWritten)
            return
        }
        val stream = out
        if (stream == null) {
            stopQuietly(cutTo = null)
            return
        }
        try {
            stream.write(bytes)
            stream.flush()
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            stopWithRecord(cutTo = bytesWritten)
            return
        }
        bytesWritten += bytes.size
        appendedOrdinal = pending.ordinal
        if (record is CloseRecord || record is StopRecord) {
            release()
        }
    }

    private fun writeOpening(ordinal: Long, bytes: ByteArray) {
        if (bytes.size > maxRecordBytes) {
            stopQuietly(cutTo = null)
            return
        }
        val target = try {
            fileSource()
        } catch (exc: Throwable) {
            null
        }
        if (target == null) {
            stopQuietly(cutTo = null)
            return
        }
        file = target
        try {
            if (target.exists() && target.length() > 0) {
                streams.truncate(target, 0)
            }
            val stream = streams.open(target, append = true)
            out = stream
            stream.write(JournalCodec.HEADER + bytes)
            stream.flush()
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            stopQuietly(cutTo = 0)
            return
        }
        started = true
        bytesWritten = (JournalCodec.HEADER.size + bytes.size).toLong()
        appendedOrdinal = ordinal
    }

    /**
     * Truncates any partial tail, then writes the terminal marker; skips the marker when truncation is not possible.
     */
    private fun stopWithRecord(cutTo: Long) {
        markStopped()
        release()
        val target = file ?: return
        if (cutBack(target, cutTo)) {
            try {
                streams.open(target, append = true).use { stream ->
                    stream.write(JournalCodec.encode(StopRecord))
                    stream.flush()
                }
            } catch (exc: Throwable) {
                errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            }
        }
    }

    /**
     * Stops with no stop record, cutting the file to [cutTo] bytes when given.
     */
    private fun stopQuietly(cutTo: Long?) {
        markStopped()
        val target = file
        release()
        if (target != null && cutTo != null) {
            cutBack(target, cutTo)
        }
    }

    private fun cutBack(target: File, length: Long): Boolean = try {
        if (target.exists() && target.length() != length) {
            streams.truncate(target, length)
        }
        true
    } catch (exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
        false
    }

    private fun markStopped() {
        writeStopped = true
        refusing = true
        stopped = true
        countStop()
    }

    private fun countStop() {
        if (stopCounted.compareAndSet(false, true)) {
            counter.count(StateCounter.JOURNAL_STOPPED)
        }
    }

    private fun release() {
        try {
            out?.close()
        } catch (ignored: Throwable) {
        }
        out = null
    }

    /**
     * Releases the open file. Must run on the worker, after every record of the part was handed over.
     */
    fun close() {
        release()
    }

    companion object {
        const val FILE_NAME: String = "state_journal.bin"
        const val MAX_FILE_BYTES: Long = 12L * 1024 * 1024
        const val MAX_RECORD_BYTES: Int = 1024 * 1024
    }
}

/**
 * How the writer opens and cuts its file. Tests replace it to make a write fail part way.
 */
interface JournalStreams {
    fun open(file: File, append: Boolean): OutputStream
    fun truncate(file: File, length: Long)

    object Files : JournalStreams {
        override fun open(file: File, append: Boolean): OutputStream = FileOutputStream(file, append)

        override fun truncate(file: File, length: Long) {
            RandomAccessFile(file, "rw").use { it.setLength(length) }
        }
    }
}
