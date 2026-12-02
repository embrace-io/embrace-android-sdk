package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Emits a log record for each recorded change and part opening, for the app's own log processors and exporters only.
 *
 * It takes no lock. The recorder adds each event to a queue that needs none, in sequence order, and hands the journal the event
 * itself as the record's entry. When the journal settles that entry, as written or as dropped, the event is released to the
 * dedicated [worker], which emits the written ones in queue order and lets the dropped ones go. An event that waits for its
 * record holds back the events behind it, so none is emitted out of order.
 */
class StateReplay(
    private val loggerProvider: () -> Logger,
    private val worker: BackgroundWorker,
    private val processIdentifierProvider: () -> String,
    private val verbose: Boolean,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxWaitingEvents: Int = MAX_WAITING_EVENTS,
) : StateReplaySink {

    private val queue = ConcurrentLinkedQueue<PendingEvent>()

    // counts the events in the queue, whether they wait for their record or for the worker
    private val waiting = AtomicInteger()
    private val drainScheduled = AtomicBoolean(false)
    private val drainTask = Runnable { drain() }

    // marked as the SDK's own, as every log it makes is, and as given its time, which is the change's
    private val emitContext: Context = rootContext()
        .set(StateContextKeys.APP_ONLY_RECORD, true)
        .set(StateContextKeys.SDK_LOG, true)

    override fun queueSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot): StateJournalEntry? {
        if (opening.entries.isEmpty()) {
            return null
        }
        // a snapshot event is never left out for the bound
        return enqueue(PendingEvent(opening, snapshot, null))
    }

    override fun queueChange(change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?): StateJournalEntry? {
        if (waiting.get() >= maxWaitingEvents) {
            telemetryService.trackAppliedLimit(StateDropCount.CHANGE_EVENT.telemetryName, AppliedLimitType.DROP)
            return null
        }
        return enqueue(PendingEvent(change, snapshot, previous))
    }

    private fun enqueue(event: PendingEvent): PendingEvent {
        waiting.incrementAndGet()
        queue.add(event)
        return event
    }

    /**
     * Schedules a drain when the head of the queue is settled. An event settled behind an unsettled head waits for the head.
     * Not private, as the events call it and a private call from them needs an accessor.
     */
    internal fun release() {
        if (queue.peek()?.isSettled == true && drainScheduled.compareAndSet(false, true)) {
            scheduleDrain()
        }
    }

    private fun scheduleDrain() {
        // the SDK's own pool hands back a task it already canceled once it is shut down, rather than throwing
        val rejected = try {
            worker.submit(drainTask).isCancelled
        } catch (ignored: Exception) {
            true
        }
        if (rejected) {
            drainScheduled.set(false)
        }
    }

    private fun drain() {
        while (true) {
            var head = queue.peek()
            while (head != null && head.isSettled) {
                queue.poll()
                waiting.decrementAndGet()
                if (head.isWritten) {
                    emit(head)
                }
                head = queue.peek()
            }
            drainScheduled.set(false)
            // a head settled after the last look would otherwise wait for the next settle
            if (queue.peek()?.isSettled != true || !drainScheduled.compareAndSet(false, true)) {
                return
            }
        }
    }

    private fun emit(event: PendingEvent) {
        try {
            when (val record = event.record) {
                is StateJournalRecord.Change -> emitChange(record, event.snapshot, event.previous)
                is StateJournalRecord.Opening -> emitSnapshot(record, event.snapshot)
                else -> Unit
            }
        } catch (exc: Throwable) {
            telemetryService.trackAppliedLimit(StateDropCount.CHANGE_EVENT.telemetryName, AppliedLimitType.DROP)
            errorHandler.trackSdkError(SdkErrorType.StateChangeEventFail, exc)
        }
    }

    private fun emitChange(change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?) {
        emitRecord(StateAttributeKeys.CHANGE_EVENT_NAME, change.timeMs) {
            // the change's own attributes go first so that the SDK's value wins on a shared key
            change.attributes.forEach { (key, value) -> setStringAttribute(key, value) }
            setCommonAttributes(change.seq)
            setStringAttribute(StateAttributeKeys.NAME, change.name)
            setStringAttribute(StateAttributeKeys.NEW_VALUE, change.value)
            if (change.generated) {
                setStringAttribute(StateAttributeKeys.NEW_VALUE_TYPE, StateAttributeKeys.SYSTEM_VALUE_TYPE)
            }
            if (previous != null) {
                setStringAttribute(StateAttributeKeys.PREVIOUS_VALUE, previous.value)
                if (previous.generated) {
                    setStringAttribute(StateAttributeKeys.PREVIOUS_VALUE_TYPE, StateAttributeKeys.SYSTEM_VALUE_TYPE)
                }
            }
            if (verbose) {
                snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
            }
        }
    }

    private fun emitSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot) {
        emitRecord(StateAttributeKeys.SNAPSHOT_EVENT_NAME, opening.startTimeMs) {
            setCommonAttributes(opening.seq)
            snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
        }
    }

    private fun AttributesMutator.setCommonAttributes(seq: Long) {
        setStringAttribute(EMB_TYPE_KEY, StateAttributeKeys.TELEMETRY_TYPE_STATE)
        setLongAttribute(StateAttributeKeys.SEQ, seq)
        setStringAttribute(StateAttributeKeys.ENTITY_TYPE, StateAttributeKeys.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateAttributeKeys.ENTITY_ID, processIdentifierProvider())
    }

    private inline fun emitRecord(eventName: String, timeMs: Long, crossinline attributes: AttributesMutator.() -> Unit) {
        loggerProvider().emit(
            body = null,
            eventName = eventName,
            timestamp = timeMs.millisToNanos(),
            // zero has the logger read its clock, so the observed time is when the event is made
            observedTimestamp = 0,
            context = emitContext,
            severityNumber = SeverityNumber.INFO,
            severityText = SEVERITY_TEXT,
        ) {
            attributes()
        }
    }

    /**
     * An event waiting in the queue, which is also the entry its record travels to the journal in.
     */
    private inner class PendingEvent(
        override val record: StateJournalRecord,
        val snapshot: StateSnapshot,
        val previous: StateEntry?,
    ) : StateJournalEntry {

        private val outcome = AtomicInteger(PENDING)

        val isSettled: Boolean
            get() = outcome.get() != PENDING

        val isWritten: Boolean
            get() = outcome.get() == WRITTEN

        override fun settle(written: Boolean) {
            // only the first settle counts: a hand-over that threw may be followed by the writer's own
            if (outcome.compareAndSet(PENDING, if (written) WRITTEN else DROPPED)) {
                release()
            }
        }
    }

    private companion object {
        const val MAX_WAITING_EVENTS = 1000
        const val EMB_TYPE_KEY = "emb.type"
        const val SEVERITY_TEXT = "INFO"
        const val PENDING = 0
        const val WRITTEN = 1
        const val DROPPED = 2
    }
}
