package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecordProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalStopProto
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.RecordSettlement
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Writes one session part's journal. Records are taken on any thread, in the order the recorder gives them, and
 * appended by the [worker] alone. What a dead process leaves behind is therefore a prefix of the records it was
 * given: the tail may be lost, never a record in between.
 *
 * The first record that cannot be appended stops this part's journal for good: later records are refused even if they
 * would fit, as a file with a hole in it would give wrong values without saying so.
 *
 * @param fileSource opens the part's journal file, or gives null if the part's folder is not on the device
 */
class StateJournalWriter internal constructor(
    private val worker: BackgroundWorker,
    private val telemetry: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxBytes: Long,
    private val maxRecordBytes: Long,
    private val fileSource: () -> StateJournalFile?,
) : StateJournal, AutoCloseable {

    private val queue = ConcurrentLinkedQueue<QueuedRecord>()

    /**
     * How many records were queued since the drain last found the queue empty. Above zero, a drain is due or running.
     */
    private val undrained = AtomicInteger()
    private val drain = Runnable(::drainQueue)

    @Volatile
    override var stopped: Boolean = false
        private set

    @Volatile
    private var handOverFailed = false

    // touched by the worker alone
    private var file: StateJournalFile? = null

    override fun append(record: StateJournalRecord, settlement: RecordSettlement?): Boolean {
        if (handOverFailed) {
            settlement?.onSettled(false)
            return true
        }
        queue.add(QueuedRecord(record, settlement))
        if (undrained.getAndIncrement() != 0) {
            return true
        }
        // a worker that was shut down rejects the task by handing back one it has already canceled
        val handedOver = try {
            !worker.submit(drain).isCancelled
        } catch (exc: Throwable) {
            false
        }
        if (!handedOver) {
            handOverFailed = true
            stopped = true
            // no drain is running, as the queue was empty: nothing else will settle what is queued
            while (true) {
                val queued = queue.poll() ?: break
                queued.settlement?.onSettled(false)
            }
        }
        return handedOver
    }

    /**
     * Releases the file. It runs on the worker, after every record handed over before it.
     */
    override fun close() {
        val open = file ?: return
        file = null
        errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail, open::close)
    }

    private fun drainQueue() {
        var seen = undrained.get()
        while (seen != 0) {
            while (true) {
                val queued = queue.poll() ?: break
                val written = write(queued.record)
                queued.settlement?.onSettled(written)
            }
            seen = undrained.addAndGet(-seen)
        }
    }

    /**
     * @return whether the record is in the file
     */
    private fun write(record: StateJournalRecord): Boolean {
        if (stopped) {
            return false
        }
        val isOpening = record is StateJournalRecord.Opening
        val frame = try {
            record.toFrame()
        } catch (exc: Throwable) {
            stopAfterFailedWrite(exc, isOpening, wholeBytes = file?.size ?: 0)
            return false
        }
        if (frame.size > maxRecordBytes) {
            stop(writeStopRecord = !isOpening)
            return false
        }
        val open = file ?: openFile() ?: return false
        val bytes = if (isOpening) VERSION_HEADER + frame else frame
        if (open.size + bytes.size > maxBytes - STOP_FRAME.size) {
            stop(writeStopRecord = !isOpening)
            return false
        }
        val wholeBytes = open.size
        return try {
            open.append(bytes)
            true
        } catch (exc: Throwable) {
            stopAfterFailedWrite(exc, isOpening, wholeBytes)
            false
        }
    }

    private fun openFile(): StateJournalFile? {
        val opened = try {
            fileSource()
        } catch (exc: Throwable) {
            stopAfterFailedWrite(exc, isOpening = true, wholeBytes = 0)
            return null
        }
        if (opened == null) {
            // the part's folder is gone, which whichever of the part's other writers finds it first reports
            stop(writeStopRecord = false)
        }
        file = opened
        return opened
    }

    /**
     * A failed append can leave part of a record, which would read as the torn record a kill leaves and hide the
     * stop. So the file is truncated right after its last complete record before the stop is written.
     */
    private fun stopAfterFailedWrite(cause: Throwable, isOpening: Boolean, wholeBytes: Long) {
        errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, cause)
        val cutBack = try {
            file?.cutBackTo(if (isOpening) 0 else wholeBytes)
            true
        } catch (exc: IOException) {
            false
        }
        stop(writeStopRecord = cutBack && !isOpening)
    }

    private fun stop(writeStopRecord: Boolean) {
        stopped = true
        StateCount.JOURNAL_STOPPED.track(telemetry)
        if (writeStopRecord) {
            try {
                file?.append(STOP_FRAME)
            } catch (exc: IOException) {
                // a reader then takes the journal for one torn by a kill, which is still the start of what was handed over
            }
        }
    }

    private class QueuedRecord(val record: StateJournalRecord, val settlement: RecordSettlement?)

    companion object {
        internal const val FORMAT_VERSION = 1

        internal val VERSION_HEADER: ByteArray =
            StateJournalProto.ADAPTER.encode(StateJournalProto(format_version = FORMAT_VERSION))

        internal val STOP_FRAME: ByteArray = StateJournalRecordProto(stop = StateJournalStopProto()).toFrame()

        /**
         * A writer for the journal of the session part that [target] writes to.
         */
        fun create(
            target: SessionPartWriteTarget,
            worker: BackgroundWorker,
            telemetry: InternalTelemetryService,
            errorHandler: ErrorHandler,
        ): StateJournalWriter = StateJournalWriter(
            worker = worker,
            telemetry = telemetry,
            errorHandler = errorHandler,
            maxBytes = MAX_PART_FILE_BYTES,
            maxRecordBytes = MAX_RECORD_BYTES,
            fileSource = {
                target.existingPartDir()?.let { partDir ->
                    AppendOnlyStateJournalFile(File(partDir, STATE_JOURNAL_FILE_NAME), target.counters)
                }
            },
        )
    }
}
