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
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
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
 *
 * Every entry handed over is settled once, as written after its append or as dropped, so an event waiting on it is never
 * left waiting by a journal that will not write it.
 */
class StateJournalWriter internal constructor(
    private val target: SessionPartWriteTarget,
    private val worker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
    private val maxBytes: Long,
    private val maxRecordBytes: Long,
    private val openFile: (File) -> AppendOnlyFile,
) : StateJournal, AutoCloseable {

    constructor(
        target: SessionPartWriteTarget,
        worker: BackgroundWorker,
        errorHandler: ErrorHandler,
        telemetryService: InternalTelemetryService,
    ) : this(
        target = target,
        worker = worker,
        errorHandler = errorHandler,
        telemetryService = telemetryService,
        maxBytes = MAX_PART_FILE_BYTES,
        maxRecordBytes = MAX_RECORD_BYTES,
        openFile = ::StreamAppendOnlyFile,
    )

    private val queue = ConcurrentLinkedQueue<StateJournalEntry>()
    private val drainScheduled = AtomicBoolean(false)
    private val drainTask = Runnable { drain() }

    /** Set once nothing more is taken, whether the hand-over or the write failed. */
    @Volatile
    private var refusing = false

    /** Only touched on [worker]. */
    private var file: AppendOnlyFile? = null
    private var writing = true
    private var started = false

    override val stopped: Boolean
        get() = refusing

    override fun handOver(entry: StateJournalEntry): HandOverResult {
        if (refusing) {
            settle(entry, false)
            return HandOverResult.REFUSED
        }
        queue.add(entry)
        if (drainScheduled.compareAndSet(false, true) && !submitDrain()) {
            refusing = true
            // this thread holds the drain flag, so no drain will take what is queued: what a drain already took it settles
            dropQueued()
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
     * After shutdown the SDK's worker returns an already canceled task instead of throwing. Both outcomes mean the drain
     * was not accepted.
     */
    private fun submitDrain(): Boolean = try {
        !worker.submit(drainTask).isCancelled
    } catch (ignored: Exception) {
        false
    }

    private fun drain() {
        while (true) {
            var entry = queue.poll()
            while (entry != null) {
                settle(entry, writing && appendOrStop(entry.record))
                entry = queue.poll()
            }
            drainScheduled.set(false)
            // a record queued after the last poll and before the flag was cleared would otherwise wait for the next
            // hand-over
            if (queue.isEmpty() || !drainScheduled.compareAndSet(false, true)) {
                return
            }
        }
    }

    private fun dropQueued() {
        var entry = queue.poll()
        while (entry != null) {
            settle(entry, false)
            entry = queue.poll()
        }
    }

    private fun settle(entry: StateJournalEntry, written: Boolean) {
        errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail) { entry.settle(written) }
    }

    /**
     * Returns whether [record] was appended. A throw nothing below expects still ends the journal, so the file never skips a
     * record it was handed.
     */
    private fun appendOrStop(record: StateJournalRecord): Boolean = try {
        append(record)
    } catch (exc: Exception) {
        val open = file
        if (open != null) {
            failWrite(open, exc)
        } else {
            trackFailure(exc)
            stopWriting()
        }
        false
    }

    private fun append(record: StateJournalRecord): Boolean {
        val journalFile = file ?: openJournalFile() ?: return false
        val proto = try {
            record.toProto()
        } catch (exc: Exception) {
            failWrite(journalFile, exc)
            return false
        }
        val recordBytes = StateJournalRecordProto.ADAPTER.encodedSize(proto).toLong()
        val frame = StateJournalFormat.frame(proto)
        val bytes = if (started) frame else StateJournalFormat.VERSION_FRAME + frame
        val stopRoom = StateJournalFormat.STOP_FRAME.size
        return when {
            recordBytes > maxRecordBytes -> stopForLimit(journalFile)
            journalFile.size + bytes.size + stopRoom > maxBytes -> stopForLimit(journalFile)
            else -> write(journalFile, bytes)
        }
    }

    private fun write(journalFile: AppendOnlyFile, bytes: ByteArray): Boolean {
        val lastWhole = journalFile.size
        try {
            journalFile.append(bytes)
        } catch (exc: Exception) {
            failWrite(journalFile, exc, lastWhole)
            return false
        }
        started = true
        target.counters.recordWrite(bytes.size.toLong())
        return true
    }

    private fun openJournalFile(): AppendOnlyFile? {
        val partDir = target.directory?.let(target::partDirIfPresent)
        if (partDir == null) {
            // the folder's own error, and the first of the part's other writers to find it gone, report it; this writer does not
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
    private fun stopForLimit(journalFile: AppendOnlyFile): Boolean {
        stopWriting()
        if (started) {
            appendStopRecord(journalFile)
        }
        return false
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
    }

    private fun trackFailure(exc: Throwable) {
        // a write that failed because the folder went is reported by the part's other writers, and not again here
        if (target.directory?.let(target::partDirIfPresent) == null) {
            return
        }
        errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
    }
}
