package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Takes the state records of one session part from the recorder and has them appended to the part's journal file on
 * [worker], the one thread that writes the part's files.
 *
 * Hand-over happens inside the recorder's critical section, which keeps the queue in sequence order.
 * Handing over is therefore only an insert into a queue, and a request to the worker when none is already waiting to
 * run. A burst of changes wakes the worker once.
 */
internal class PartStateJournal(
    private val writer: StateJournalWriter,
    private val worker: BackgroundWorker,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) : StateJournal, AutoCloseable {

    private val pending = ConcurrentLinkedQueue<PendingRecord>()
    private val drainRequested = AtomicBoolean(false)
    private val stopCounted = AtomicBoolean(false)
    private val drainTask = Runnable(::drain)

    @Volatile
    override var stopped: Boolean = false
        private set

    override fun handOver(record: StateJournalRecord, settlement: StateRecordSettlement?): Boolean {
        val handed = PendingRecord(record, settlement)
        pending.add(handed)
        if (!drainRequested.compareAndSet(false, true) || requestDrain()) {
            return true
        }
        drainRequested.set(false)
        stopped = true
        // an in-flight drain may have dequeued the record already, in which case that drain settles it
        if (pending.remove(handed)) {
            settle(handed, written = false)
        }
        // false makes the caller count the stop, which it must not do twice
        return !stopCounted.compareAndSet(false, true)
    }

    /**
     * Releases the journal's file. This has to run on [worker], after every record of the part has been handed over.
     */
    override fun close() {
        writer.close()
    }

    /**
     * Schedules a drain on [worker]. After shutdown the executor returns an already-cancelled future,
     * which is a request that failed just as one that throws is.
     */
    private fun requestDrain(): Boolean = try {
        !worker.submit(drainTask).isCancelled
    } catch (exc: Throwable) {
        false
    }

    private fun drain() {
        // cleared before the queue is read, so a record queued after the last one taken here asks for another drain
        drainRequested.set(false)
        while (true) {
            val next = pending.poll() ?: return
            val written = errorHandler.guardSdkCode(SdkErrorType.StateJournalWriteFail, false) { writer.append(next.record) }
            if (!written && writer.stopped) {
                stopped = true
                if (stopCounted.compareAndSet(false, true)) {
                    StateCount.JOURNAL_STOPPED.countOn(telemetryService)
                }
            }
            settle(next, written)
        }
    }

    private fun settle(record: PendingRecord, written: Boolean) {
        val settlement = record.settlement ?: return
        errorHandler.guardSdkCode(SdkErrorType.StateEventEmitFail) { settlement.settle(written) }
    }

    private class PendingRecord(val record: StateJournalRecord, val settlement: StateRecordSettlement?)
}
