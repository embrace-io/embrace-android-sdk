package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.StateEventLogger
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Emits log events for the app's own log processors and exporters that mirror what each session part's journal records:
 * one when a part opens with at least one state value, and one per journaled change.
 *
 * Events mirror the journal, which stays authoritative. An event is created only once its journal record has been
 * appended, events go out one by one in journal order, and when a journal stops accepting records the events for that
 * part stop too. While the recorder's lock is held an event is only queued, and at most the [worker] is asked to make a
 * pass; the [worker], which does nothing else, builds and emits it. Because the app's log processors execute on that
 * worker, a slow one delays only the events queued behind it.
 *
 * Up to [maxWaiting] events may be pending, whether they await the journal append or the worker. A change arriving when
 * that many are pending is dropped and counted. Opening events are never dropped, so the limit is soft.
 */
class StateEventEmitter(
    private val worker: BackgroundWorker,
    private val logger: StateEventLogger,
    private val clock: Clock,
    private val verbose: Boolean,
    private val processIdentifierProvider: () -> String,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxWaiting: Int = MAX_WAITING_STATE_EVENTS,
) : StateChangeListener {

    private class Pending(
        val progress: StateJournalProgress,
        val ordinal: Int,
        val change: StateJournalRecord.Change?,
        val snapshot: StateSnapshot,
        val previous: StateValue?,
        val partStartTimeMs: Long,
    )

    private val queue = ConcurrentLinkedQueue<Pending>()
    private val waiting = AtomicInteger()
    private val leftOut = AtomicInteger()
    private val drainQueued = AtomicBoolean()
    private val drainTask = Runnable(::drain)

    override fun onPartOpened(progress: StateJournalProgress, ordinal: Int, startTimeMs: Long, snapshot: StateSnapshot) {
        if (snapshot.isEmpty()) {
            return
        }
        enqueue(Pending(progress, ordinal, null, snapshot, null, startTimeMs))
    }

    override fun onChange(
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
        enqueue(Pending(progress, ordinal, change, snapshot, previous, 0L))
    }

    private fun enqueue(pending: Pending) {
        waiting.incrementAndGet()
        queue.add(pending)

        // the write can be over before the event is queued, and no later write is sure to follow and send it on
        val progress = pending.progress
        if (progress.stopped || pending.ordinal <= progress.appended) {
            onJournalProgress()
        }
    }

    /**
     * Says that a journal has had records appended to it, or has stopped. Whatever writes journals calls it, from its own
     * thread, after each write.
     */
    fun onJournalProgress() {
        if (drainQueued.compareAndSet(false, true)) {
            try {
                worker.submit(drainTask)
            } catch (exc: Throwable) {
                drainQueued.set(false)
                errorHandler.trackSdkError(SdkErrorType.StateEventEmitFail, exc)
            }
        }
    }

    /**
     * How many events are waiting to be emitted.
     */
    fun waitingCount(): Int = waiting.get()

    private fun drain() {
        drainQueued.set(false)
        repeat(leftOut.getAndSet(0)) {
            telemetryService.trackAppliedLimit(EVENT_LEFT_OUT, AppliedLimitType.DROP)
        }
        var head = queue.peek()
        while (head != null && settle(head)) {
            head = queue.peek()
        }
    }

    /**
     * Emits the event at the head of the queue if its record is on the device, or lets it go if its journal stopped
     * before the record got there. Returns false if neither is so yet, and the event has to wait.
     */
    private fun settle(head: Pending): Boolean {
        // read in this order: once a journal is seen to have stopped, the count of what it appended is final
        val stopped = head.progress.stopped
        val appended = head.progress.appended
        if (head.ordinal > appended && !stopped) {
            return false
        }
        queue.poll()
        waiting.decrementAndGet()
        if (head.ordinal <= appended) {
            emit(head)
        }
        return true
    }

    private fun emit(pending: Pending) {
        try {
            val change = pending.change
            if (change == null) {
                logger.emit(StateAttributes.SNAPSHOT_EVENT_NAME, pending.partStartTimeMs, clock.now()) {
                    setCommon(pending.snapshot.seq)
                    setEveryValue(pending.snapshot)
                }
            } else {
                logger.emit(StateAttributes.CHANGE_EVENT_NAME, change.timeMs, clock.now()) {
                    // the change's own attributes go first, so that one of the SDK's own of the same key is the one sent
                    for ((key, value) in change.attributes) {
                        setStringAttribute(key, value)
                    }
                    setCommon(change.seq)
                    setStringAttribute(StateAttributes.NAME, change.name)
                    setStringAttribute(StateAttributes.NEW_VALUE, change.value.text)
                    if (change.value.generated) {
                        setStringAttribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM)
                    }
                    val previous = pending.previous
                    if (previous != null) {
                        setStringAttribute(StateAttributes.PREVIOUS_VALUE, previous.text)
                        if (previous.generated) {
                            setStringAttribute(StateAttributes.PREVIOUS_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM)
                        }
                    }
                    if (verbose) {
                        setEveryValue(pending.snapshot)
                    }
                }
            }
        } catch (exc: Throwable) {
            // drop only this event; later ones are still emitted
            telemetryService.trackAppliedLimit(EVENT_LEFT_OUT, AppliedLimitType.DROP)
            errorHandler.trackSdkError(SdkErrorType.StateEventEmitFail, exc)
        }
    }

    private fun AttributesMutator.setCommon(seq: Long) {
        setStringAttribute(EmbType.State.key, EmbType.State.value)
        setLongAttribute(StateAttributes.SEQ, seq)
        setStringAttribute(StateAttributes.ENTITY_TYPE, StateAttributes.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateAttributes.ENTITY_ID, processIdentifierProvider())
    }

    private fun AttributesMutator.setEveryValue(snapshot: StateSnapshot) {
        for (i in 0 until snapshot.size) {
            val keys = snapshot.keys(i)
            val value = snapshot.value(i)
            setStringAttribute(keys.value, value.text)
            if (value.generated) {
                setStringAttribute(keys.valueType, StateAttributes.VALUE_TYPE_SYSTEM)
            }
        }
    }

    companion object {

        /**
         * What an event that was left out is counted under in the SDK's own telemetry.
         */
        const val EVENT_LEFT_OUT: String = "state_event"
    }
}
