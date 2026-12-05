package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.countState
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Re-emits journaled changes and part snapshots as log events for the app's own exporters. A dedicated [worker] isolates slow app
 * log processors from the rest of the SDK.
 *
 * Enqueueing is lock-free. Each event is gated on its journal record: it is emitted once the record is written and discarded if the
 * write fails, strictly in sequence order. The queue is capped at [maxWaiting]; overflowing change events are dropped while snapshot
 * events are always queued.
 */
class StateReplay(
    private val worker: BackgroundWorker,
    private val emitter: StateEventEmitter,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxWaiting: Int = StateLimits.MAX_WAITING_EVENTS,
) : StateEventQueue {

    private val queue = ConcurrentLinkedQueue<StateEvent>()
    private val waiting = AtomicInteger()
    private val drainPending = AtomicBoolean()
    private val onSettled: () -> Unit = ::scheduleDrain

    override fun changeEvent(change: JournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): StateEvent =
        StateEvent.Change(
            seq = change.seq,
            timestampMs = change.timestampMs,
            snapshot = snapshot,
            onSettled = onSettled,
            name = change.name,
            value = change.value,
            previous = previous,
            attributes = change.attributes,
        )

    override fun snapshotEvent(seq: Long, partStartMs: Long, snapshot: StateSnapshot): StateEvent =
        StateEvent.Snapshot(seq, partStartMs, snapshot, onSettled)

    override fun tell(event: StateEvent): Boolean {
        // only the recorder adds, under its lock, so the check and the add do not race another add
        if (event is StateEvent.Change && waiting.get() >= maxWaiting) {
            return false
        }
        waiting.incrementAndGet()
        queue.add(event)
        if (event.status != StateEvent.Status.PENDING) {
            scheduleDrain()
        }
        return true
    }

    private fun scheduleDrain() {
        if (!drainPending.compareAndSet(false, true)) {
            return
        }
        val scheduled = try {
            !worker.submit(Runnable(::drain)).isCancelled
        } catch (exc: Throwable) {
            false
        }
        if (!scheduled) {
            drainPending.set(false)
        }
    }

    private fun drain() {
        while (true) {
            val head = queue.peek()
            if (head == null || head.status == StateEvent.Status.PENDING) {
                drainPending.set(false)
                // an event settled after the peek found a drain pending, so look again before leaving it
                val next = queue.peek()
                if (next == null || next.status == StateEvent.Status.PENDING || !drainPending.compareAndSet(false, true)) {
                    return
                }
                continue
            }
            queue.poll()
            waiting.decrementAndGet()
            if (head.status == StateEvent.Status.WRITTEN) {
                emit(head)
            }
        }
    }

    private fun emit(event: StateEvent) {
        try {
            emitter.emit(event)
        } catch (exc: Throwable) {
            telemetryService.countState(StateCount.CHANGE_EVENT)
            errorHandler.trackSdkError(SdkErrorType.StateReplayEmitFail, exc)
        }
    }
}
