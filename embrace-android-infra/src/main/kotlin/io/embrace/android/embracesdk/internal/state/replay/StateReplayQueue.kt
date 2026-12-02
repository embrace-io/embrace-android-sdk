package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * FIFO of pending state events. An entry becomes eligible when its journal record resolves; [drain] runs on [worker] and
 * calls [emitter] for the eligible head entries.
 */
class StateReplayQueue(
    private val worker: BackgroundWorker,
    private val emitter: StateEventEmitter,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val includeValues: Boolean,
    private val maxWaiting: Int = MAX_WAITING_EVENTS,
) : StateReplay {

    private val queue = ConcurrentLinkedQueue<Pending>()
    private val waiting = AtomicInteger()
    private val draining = AtomicBoolean()

    override fun onPartOpened(record: StateJournalRecord.Open) {
        if (record.snapshot.size > 0) {
            add(Pending(record, null, null))
        }
    }

    override fun onChange(record: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): Boolean {
        if (waiting.get() >= maxWaiting) {
            return false
        }
        add(Pending(record, previous, if (includeValues) snapshot else null))
        return true
    }

    private fun add(pending: Pending) {
        waiting.incrementAndGet()
        queue.add(pending)
        pending.record.setResolutionListener { written ->
            pending.outcome = if (written) Outcome.WRITTEN else Outcome.DROPPED
            schedule()
        }
    }

    private fun schedule() {
        if (draining.compareAndSet(false, true)) {
            try {
                worker.submit(::drain)
            } catch (_: Throwable) {
                draining.set(false)
            }
        }
    }

    private fun drain() {
        while (true) {
            var head = queue.peek()
            while (head != null && head.outcome != Outcome.UNRESOLVED) {
                queue.poll()
                waiting.decrementAndGet()
                if (head.outcome == Outcome.WRITTEN) {
                    emit(head)
                }
                head = queue.peek()
            }
            draining.set(false)

            // an event settled between the last look and the flag being lowered would otherwise wait for the next one
            val next = queue.peek()
            if (next == null || next.outcome == Outcome.UNRESOLVED || !draining.compareAndSet(false, true)) {
                return
            }
        }
    }

    private fun emit(pending: Pending) {
        try {
            when (val record = pending.record) {
                is StateJournalRecord.Change -> emitter.emitChange(record, pending.previous, pending.after)
                is StateJournalRecord.Open -> emitter.emitSnapshot(record)
                else -> Unit
            }
        } catch (failure: Throwable) {
            try {
                telemetryService.trackAppliedLimit(StateCounts.EVENT_LEFT_OUT, AppliedLimitType.DROP)
                errorHandler.trackSdkError(SdkErrorType.StateReplayFail, failure)
            } catch (_: Throwable) {
                // one bad event must not stop the drain
            }
        }
    }

    private class Pending(
        val record: StateJournalRecord,
        val previous: StateValue?,
        val after: StateSnapshot?,
    ) {
        @Volatile
        var outcome: Outcome = Outcome.UNRESOLVED
    }

    private enum class Outcome {
        UNRESOLVED,
        WRITTEN,
        DROPPED,
    }

    companion object {
        const val MAX_WAITING_EVENTS: Int = 1000
    }
}
