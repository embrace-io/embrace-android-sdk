package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Writes a part's state records to its journal file in order, on a single [worker].
 *
 * [offer] only enqueues and, if no drain is scheduled, schedules one, so callers never touch the disk. Writes are append-only, except
 * that a partially failed write is truncated back to the last complete record.
 *
 * The file always holds a prefix of what was offered: after the first record that cannot be written or scheduled, everything else is
 * rejected. When writing stops because of the size cap, an oversized record or an I/O failure, a stop record is appended (space for
 * it is reserved under the cap). [onStopped] fires once, on the thread that detected the stop.
 */
class StateJournalWriter(
    private val target: SessionPartWriteTarget,
    private val directory: SessionPartDirectory,
    private val worker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val onStopped: () -> Unit,
    private val openFile: (File) -> JournalFile = ::FileJournalFile,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
) : StateJournal, AutoCloseable {

    private val codec = JournalCodec()
    private val queue = ConcurrentLinkedQueue<PendingRecord>()

    /** Set while an append has been asked of the worker and has not finished draining the queue. */
    private val appendPending = AtomicBoolean(false)
    private val stopReported = AtomicBoolean(false)

    /** Set where the writer stopped writing: nothing queued after it is appended. */
    @Volatile
    private var writeStopped = false

    /** Set by an external halt: later records are rejected while already-queued ones still drain. */
    @Volatile
    private var offersClosed = false

    /** Whether nothing more is appended for this part. Read without a lock by whatever hands records over. */
    override val stopped: Boolean
        get() = writeStopped || offersClosed

    /** Touched only on the worker. */
    private var file: JournalFile? = null
    private var opened = false
    private var closed = false

    /**
     * Hands [record] to the worker to append, telling [settlement] once whether it was. Returns false, with nothing thrown, where the
     * writer has stopped or the record could not be handed to the worker, in which case the journal is stopped and nothing more is
     * handed over.
     */
    override fun offer(record: JournalRecord, settlement: JournalSettlement?): Boolean {
        if (stopped) {
            settlement?.settled(false)
            return false
        }
        queue.add(PendingRecord(record, settlement))
        if (!appendPending.compareAndSet(false, true)) {
            return true
        }
        val handed = try {
            !worker.submit(Runnable(::drain)).isCancelled
        } catch (exc: Throwable) {
            false
        }
        if (!handed) {
            appendPending.set(false)
            stop()
            // no append is under way to take what waits, so none of it will be written
            refuseQueued()
        }
        return handed
    }

    override fun stopWithoutRecord() {
        offersClosed = true
        reportStop()
    }

    /**
     * Releases the file. This runs on the worker, after every append asked of it before.
     */
    override fun close() {
        closed = true
        errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail) {
            file?.close()
        }
        file = null
    }

    private fun drain() {
        while (true) {
            val pending = queue.poll()
            if (pending == null) {
                appendPending.set(false)
                // a record handed over after the poll and before the flag was cleared found an append pending
                if (queue.isEmpty() || !appendPending.compareAndSet(false, true)) {
                    return
                }
                continue
            }
            val written = try {
                append(pending.record)
            } catch (exc: Throwable) {
                errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
                stop()
                false
            }
            pending.settlement?.settled(written)
        }
    }

    private fun append(record: JournalRecord): Boolean {
        if (writeStopped || closed) {
            return false
        }
        val frame = try {
            codec.recordFrame(record)
        } catch (exc: Throwable) {
            // a serialization error is handled like an IO error
            return failWrite(exc)
        }
        return if (opened) appendRecord(frame) else appendOpening(frame)
    }

    private fun appendOpening(frame: ByteArray): Boolean {
        if (frame.size > maxRecordBytes) {
            stop()
            return false
        }
        val partDir = target.partDirIfPresent(directory) ?: return stopForMissingFolder()
        val journal = try {
            openFile(File(partDir, STATE_JOURNAL_FILE_NAME)).also { file = it }
        } catch (exc: Throwable) {
            return failWrite(exc)
        }
        return try {
            journal.append(codec.versionFrame + frame)
            opened = true
            true
        } catch (exc: Throwable) {
            // an opening that did not land leaves no journal at all, and so no stop record either
            trackWriteFailure(exc)
            cutBack(journal, 0)
            stop()
            false
        }
    }

    private fun appendRecord(frame: ByteArray): Boolean {
        val journal = file ?: return failWrite(IOException("Journal not open"))
        if (frame.size > maxRecordBytes || journal.size + frame.size + codec.stopFrame.size > maxBytes) {
            appendStop(journal)
            return false
        }
        val lastWhole = journal.size
        return try {
            journal.append(frame)
            true
        } catch (exc: Throwable) {
            trackWriteFailure(exc)
            if (cutBack(journal, lastWhole)) {
                appendStop(journal)
            } else {
                stop()
            }
            false
        }
    }

    private fun failWrite(exc: Throwable): Boolean {
        trackWriteFailure(exc)
        file?.let(::appendStop) ?: stop()
        return false
    }

    private fun appendStop(journal: JournalFile) {
        stop()
        try {
            journal.append(codec.stopFrame)
        } catch (exc: Throwable) {
            trackWriteFailure(exc)
        }
    }

    private fun cutBack(journal: JournalFile, size: Long): Boolean = try {
        journal.truncate(size)
        true
    } catch (exc: Throwable) {
        trackWriteFailure(exc)
        false
    }

    private fun stopForMissingFolder(): Boolean {
        // the folder's own writers report a missing folder, so the journal reports none of its own
        stop()
        return false
    }

    private fun trackWriteFailure(exc: Throwable) {
        if (target.partDirIfPresent(directory) != null) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
        }
    }

    private fun stop() {
        writeStopped = true
        reportStop()
    }

    private fun reportStop() {
        if (stopReported.compareAndSet(false, true)) {
            onStopped()
        }
    }

    private fun refuseQueued() {
        while (true) {
            val pending = queue.poll() ?: return
            pending.settlement?.settled(false)
        }
    }

    private class PendingRecord(val record: JournalRecord, val settlement: JournalSettlement?)
}
