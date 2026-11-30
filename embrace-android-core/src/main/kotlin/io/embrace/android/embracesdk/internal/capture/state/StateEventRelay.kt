package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.StateEventSink
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateReplaySink
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Relays what state journals list to an app's own log receivers, as events.
 *
 * An event is enqueued as its journal entry is handed over, and released only after that entry has been written, so an app
 * never receives an event for a change that the journal lacks. A dedicated single worker releases events sequentially in
 * enqueue order. A slow receiver therefore delays later events only.
 */
class StateEventRelay(
    private val worker: BackgroundWorker,
    private val logger: StateEventSink,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxWaiting: Int = MAX_WAITING_EVENTS,
) : StateReplaySink {

    private val pending = ConcurrentLinkedQueue<PendingEvent>()
    private val waiting = AtomicInteger()
    private val leftOut = AtomicInteger()
    private val passQueued = AtomicBoolean(false)

    override fun onJournalOpened(progress: StateJournalProgress, ordinal: Int, startTimeMs: Long, snapshot: StateSnapshot) {
        if (snapshot.isEmpty()) {
            return
        }
        // this event is never the one left out, so it is queued whatever is already waiting
        enqueue(PendingEvent(progress, ordinal, startTimeMs, snapshot, null, null))
    }

    override fun onChangeListed(
        progress: StateJournalProgress,
        ordinal: Int,
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateValue?,
    ) {
        if (waiting.get() >= maxWaiting) {
            leftOut.incrementAndGet()
            return
        }
        enqueue(PendingEvent(progress, ordinal, change.timeMs, snapshot, change, previous))
    }

    override fun onJournalStopped() = onJournalProgress()

    /**
     * To be called whenever a journal's progress has moved on, so that the events that were waiting for it can leave.
     */
    fun onJournalProgress() {
        if (!pending.isEmpty() || leftOut.get() > 0) {
            queuePass()
        }
    }

    /**
     * How many events are waiting to be emitted.
     */
    fun waitingCount(): Int = waiting.get()

    private fun enqueue(event: PendingEvent) {
        pending.add(event)
        waiting.incrementAndGet()
        // the entry may have reached the disk before this event was queued, in which case nothing else will prompt a pass
        if (event.ready() || event.progress.stopped) {
            queuePass()
        }
    }

    private fun queuePass() {
        if (passQueued.compareAndSet(false, true)) {
            // once the SDK's workers are shut down a submit either throws or returns a task that is already cancelled. Either way
            // what was not emitted by then is not sent
            val taken = try {
                !worker.submit(::pass).isCancelled
            } catch (ignored: Throwable) {
                false
            }
            if (!taken) {
                passQueued.set(false)
            }
        }
    }

    private fun pass() {
        passQueued.set(false)
        repeat(leftOut.getAndSet(0)) { countLeftOut() }
        var head = pending.peek()
        while (head != null && (head.ready() || head.progress.stopped)) {
            pending.poll()
            waiting.decrementAndGet()

            // an entry that was not written before its journal stopped never will be. The journal stopping has been counted
            // once, so the event that goes with it is dropped without being counted again
            if (head.ready()) {
                emit(head)
            }
            head = pending.peek()
        }
    }

    private fun emit(event: PendingEvent) {
        try {
            val change = event.change
            if (change == null) {
                logger.emitSnapshot(event.timeMs, event.snapshot)
            } else {
                logger.emitChange(change, event.previous, event.snapshot)
            }
        } catch (exc: Throwable) {
            countLeftOut()
            errorHandler.trackSdkError(SdkErrorType.StateEventEmitFail, exc)
        }
    }

    private fun countLeftOut() {
        telemetryService.trackAppliedLimit(StateCounts.EVENT_LEFT_OUT, AppliedLimitType.DROP)
    }

    private class PendingEvent(
        val progress: StateJournalProgress,
        val ordinal: Int,
        val timeMs: Long,
        val snapshot: StateSnapshot,
        val change: StateJournalRecord.Change?,
        val previous: StateValue?,
    ) {
        fun ready(): Boolean = progress.writtenOrdinal >= ordinal
    }

    companion object {
        /**
         * Queue capacity: past this many pending events, a change no longer gets one.
         */
        const val MAX_WAITING_EVENTS: Int = 1000
    }
}
