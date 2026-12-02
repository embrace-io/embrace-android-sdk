package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.journal.HandOverResult
import io.embrace.android.embracesdk.internal.state.journal.StateAppendListener
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Writes one session part's state journal. [handOver] runs under the recorder's lock, so it only queues; appends
 * happen on the single [worker] in queue order, which keeps the file a prefix of the queue.
 *
 * Any failure, whether on the worker or in scheduling it, is final for this part: later records are dropped. A failure
 * found on the worker trims a torn tail and writes a stop marker, whose bytes are kept free under [maxBytes]; one at
 * scheduling leaves the file as it is.
 */
class StateJournalWriter internal constructor(
    private val target: SessionPartWriteTarget,
    private val worker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
    private val appendListener: StateAppendListener?,
    private val maxBytes: Long,
    private val maxRecordBytes: Long,
    private val openFile: (File) -> AppendOnlyFile,
) : StateJournal, AutoCloseable {

    constructor(
        target: SessionPartWriteTarget,
        worker: BackgroundWorker,
        errorHandler: ErrorHandler,
        telemetryService: InternalTelemetryService,
        appendListener: StateAppendListener?,
    ) : this(
        target = target,
        worker = worker,
        errorHandler = errorHandler,
        telemetryService = telemetryService,
        appendListener = appendListener,
        maxBytes = MAX_PART_FILE_BYTES,
        maxRecordBytes = MAX_RECORD_BYTES,
        openFile = ::StreamAppendOnlyFile,
    )

    private val queue = ConcurrentLinkedQueue<StateJournalRecord>()
    private val drainScheduled = AtomicBoolean(false)
    private val drainTask = Runnable { drain() }

    /** Set once nothing more is taken, whether the hand-over or the write failed. */
    @Volatile
    private var refusing = false

    /** Only touched on [worker]. */
    private var file: AppendOnlyFile? = null
    private var writing = true
    private var started = false

    override fun handOver(record: StateJournalRecord): HandOverResult {
        if (refusing) {
            return HandOverResult.REFUSED
        }
        queue.add(record)
        if (drainScheduled.compareAndSet(false, true) && !submitDrain()) {
            refusing = true
            notifyStopped()
            return HandOverResult.STOPPED_NOW
        }
        return HandOverResult.HANDED_OVER
    }

    /**
     * Releases the file. Runs on [worker], after every record handed over before it.
     */
    override fun close() {
        // a record handed over after this would otherwise open the file again
        writing = false
        file?.let { open ->
            file = null
            errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail, open::close)
        }
    }

    /**
     * A worker of the SDK's that has been shut down hands back a task it already canceled rather than throwing, and
     * either is a hand-over that failed.
     */
    private fun submitDrain(): Boolean = try {
        !worker.submit(drainTask).isCancelled
    } catch (ignored: Exception) {
        false
    }

    private fun drain() {
        while (true) {
            var record = queue.poll()
            while (record != null) {
                if (writing) {
                    appendOrStop(record)
                }
                record = queue.poll()
            }
            drainScheduled.set(false)
            // a record queued after the last poll and before the flag was cleared would otherwise wait for the next
            // hand-over
            if (queue.isEmpty() || !drainScheduled.compareAndSet(false, true)) {
                return
            }
        }
    }

    /**
     * A throw nothing below expects still ends the journal, so the file never skips a record it was handed.
     */
    private fun appendOrStop(record: StateJournalRecord) {
        try {
            append(record)
        } catch (exc: Exception) {
            val open = file
            if (open != null) {
                failWrite(open, exc)
            } else {
                trackFailure(exc)
                stopWriting()
            }
        }
    }

    private fun append(record: StateJournalRecord) {
        val journalFile = file ?: openJournalFile() ?: return
        val proto = try {
            record.toProto()
        } catch (exc: Exception) {
            return failWrite(journalFile, exc)
        }
        val recordBytes = StateJournalRecordProto.ADAPTER.encodedSize(proto).toLong()
        val frame = StateJournalFormat.frame(proto)
        val bytes = if (started) frame else StateJournalFormat.VERSION_FRAME + frame
        val stopRoom = StateJournalFormat.STOP_FRAME.size
        when {
            recordBytes > maxRecordBytes -> stopForLimit(journalFile)
            journalFile.size + bytes.size + stopRoom > maxBytes -> stopForLimit(journalFile)
            else -> write(journalFile, record, bytes)
        }
    }

    private fun write(journalFile: AppendOnlyFile, record: StateJournalRecord, bytes: ByteArray) {
        val lastWhole = journalFile.size
        try {
            journalFile.append(bytes)
        } catch (exc: Exception) {
            return failWrite(journalFile, exc, lastWhole)
        }
        started = true
        target.counters.recordWrite(bytes.size.toLong())
        appendListener?.let { listener ->
            errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail) { listener.onAppended(this, record) }
        }
    }

    private fun openJournalFile(): AppendOnlyFile? {
        val partDir = target.directory?.let { target.partDir(it, ::trackFailure) }
        if (partDir == null) {
            // the folder's own error is tracked once by the write target
            stopWriting()
            return null
        }
        return try {
            openFile(File(partDir, STATE_JOURNAL_FILE_NAME)).also { file = it }
        } catch (exc: Exception) {
            trackFailure(exc)
            stopWriting()
            null
        }
    }

    /**
     * Size caps are final too; there is nothing to mark where not even the opening went in.
     */
    private fun stopForLimit(journalFile: AppendOnlyFile) {
        stopWriting()
        if (started) {
            appendStopRecord(journalFile)
        }
    }

    /**
     * The stop marker goes after a successful trim only, and only once the opening is on disk.
     */
    private fun failWrite(journalFile: AppendOnlyFile, exc: Exception, lastWhole: Long = journalFile.size) {
        trackFailure(exc)
        stopWriting()
        val cut = try {
            if (journalFile.size != lastWhole) {
                journalFile.truncate(lastWhole)
            }
            true
        } catch (truncateFailure: Exception) {
            trackFailure(truncateFailure)
            false
        }
        if (cut && started) {
            appendStopRecord(journalFile)
        }
    }

    private fun appendStopRecord(journalFile: AppendOnlyFile) {
        try {
            journalFile.append(StateJournalFormat.STOP_FRAME)
            target.counters.recordWrite(StateJournalFormat.STOP_FRAME.size.toLong())
        } catch (exc: Exception) {
            trackFailure(exc)
        }
    }

    private fun stopWriting() {
        writing = false
        refusing = true
        telemetryService.trackAppliedLimit(StateDropCount.JOURNAL_STOPPED.telemetryName, AppliedLimitType.DROP)
        notifyStopped()
    }

    private fun notifyStopped() {
        appendListener?.let { listener ->
            errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail) { listener.onStopped(this) }
        }
    }

    private fun trackFailure(exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
    }
}
