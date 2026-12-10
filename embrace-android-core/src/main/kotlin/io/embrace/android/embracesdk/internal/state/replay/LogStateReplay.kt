package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.AppReceiversOnly
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.semconv.LogAttributes
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Replays the journal's records to an app's own log processors and exporters, as one log record for each change
 * and one for each session part whose opening holds a value. The records are made for the app alone and are never
 * stored for Embrace.
 *
 * Whoever reports a change only adds an event to a queue that takes no lock. An event waits there for its record,
 * and is emitted by [worker] only after its record was persisted, keeping the event stream a subset of the journal.
 * Events are emitted singly and in queue order, which is the order of their numbers.
 *
 * @param worker dedicated to this, since the emitting thread is the one an app's log processors run on
 * @param showsValues whether a change's event also lists each state's resulting value
 * @param maxWaiting how many events may wait before a change's event is left out
 */
class LogStateReplay(
    private val worker: BackgroundWorker,
    private val logger: () -> Logger,
    private val processIdentifier: () -> String,
    private val clock: Clock,
    private val showsValues: Boolean,
    private val telemetry: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxWaiting: Int,
) : StateReplay {

    private val waiting = ConcurrentLinkedQueue<PendingStateEvent>()
    private val waitingCount = AtomicInteger()
    private val wakeAsked = AtomicBoolean()
    private val emitTask = Runnable { emitSettled() }

    // one instance for every event: it only asks the worker to look at the queue
    private val wake = Runnable {
        if (wakeAsked.compareAndSet(false, true)) {
            worker.submit(emitTask)
        }
    }

    override fun onChange(event: PendingStateEvent.Change): Boolean {
        if (waitingCount.get() >= maxWaiting) {
            return false
        }
        add(event)
        return true
    }

    override fun onPartStart(event: PendingStateEvent.PartStart) {
        // never left out: it is all a receiver has of the values a part opened with
        add(event)
    }

    private fun add(event: PendingStateEvent) {
        waitingCount.incrementAndGet()
        waiting.add(event)
        event.settledListener = wake
        // the record may have been settled before the listener was there to hear of it
        if (event.outcome != PendingStateEvent.Outcome.WAITING) {
            wake.run()
        }
    }

    private fun emitSettled() {
        // cleared first, so that a record settled from here on asks for another look
        wakeAsked.set(false)
        while (true) {
            val next = waiting.peek() ?: return
            val outcome = next.outcome
            if (outcome == PendingStateEvent.Outcome.WAITING) {
                // nothing goes out ahead of an event whose record is not yet settled
                return
            }
            waiting.poll()
            waitingCount.decrementAndGet()
            if (outcome == PendingStateEvent.Outcome.WRITTEN) {
                emit(next)
            }
        }
    }

    private fun emit(event: PendingStateEvent) {
        try {
            when (event) {
                is PendingStateEvent.Change -> emitChange(event)
                is PendingStateEvent.PartStart -> emitSnapshot(event)
            }
        } catch (failure: Throwable) {
            // this event is lost; those queued after it are still emitted
            StateCount.CHANGE_EVENT.track(telemetry)
            errorHandler.trackSdkError(SdkErrorType.StateReplayEmitFail, failure)
        }
    }

    private fun emitChange(event: PendingStateEvent.Change) {
        val record = event.record
        emit(StateAttributes.CHANGE_EVENT_NAME, record.timestampMs) {
            setIdentity(record.sequence)
            setStringAttribute(StateAttributes.STATE_NAME, record.name)
            if (record.value.generated) {
                setStringAttribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.GENERATED_VALUE_TYPE)
            }
            setStringAttribute(StateAttributes.NEW_VALUE, record.value.text)
            event.previous?.let { previous ->
                if (previous.generated) {
                    setStringAttribute(StateAttributes.PREVIOUS_VALUE_TYPE, StateAttributes.GENERATED_VALUE_TYPE)
                }
                setStringAttribute(StateAttributes.PREVIOUS_VALUE, previous.text)
            }
            for ((key, value) in record.attributes) {
                // if a change's own attribute collides with a key the SDK writes here, the SDK's value wins
                if (key !in SDK_KEYS) {
                    setStringAttribute(key, value)
                }
            }
            if (showsValues) {
                setValues(event.snapshot)
            }
        }
    }

    private fun emitSnapshot(event: PendingStateEvent.PartStart) {
        emit(StateAttributes.SNAPSHOT_EVENT_NAME, event.partStartMs) {
            setIdentity(event.snapshot.sequence)
            setValues(event.snapshot)
        }
    }

    private fun emit(eventName: String, timestampMs: Long, attributes: AttributesMutator.() -> Unit) {
        logger().emit(
            body = null,
            eventName = eventName,
            timestamp = TimeUnit.MILLISECONDS.toNanos(timestampMs),
            observedTimestamp = TimeUnit.MILLISECONDS.toNanos(clock.now()),
            // what tells the record apart: only the context key does, because event names and attributes are app-controllable
            context = AppReceiversOnly.CONTEXT,
            severityNumber = SeverityNumber.INFO,
            severityText = SeverityNumber.INFO.name,
            attributes = attributes,
        )
    }

    private fun AttributesMutator.setIdentity(sequence: Long) {
        setStringAttribute(EmbType.State.key, EmbType.State.value)
        setLongAttribute(StateAttributes.SEQUENCE, sequence)
        setStringAttribute(StateAttributes.ENTITY_TYPE, StateAttributes.PROCESS_ENTITY_TYPE)
        setStringAttribute(StateAttributes.ENTITY_ID, processIdentifier())
    }

    private fun AttributesMutator.setValues(snapshot: StateSnapshot) {
        for (index in 0 until snapshot.size) {
            val keys = snapshot.keysAt(index)
            val value = snapshot.valueAt(index)
            if (value.generated) {
                setStringAttribute(keys.valueType, StateAttributes.GENERATED_VALUE_TYPE)
            }
            setStringAttribute(keys.value, value.text)
        }
    }

    companion object {
        /**
         * How many events may wait to be emitted before a change's event is left out.
         */
        const val MAX_WAITING_EVENTS: Int = 1000

        private val SDK_KEYS = setOf(
            EmbType.State.key,
            StateAttributes.ENTITY_TYPE,
            StateAttributes.ENTITY_ID,
            LogAttributes.LOG_RECORD_UID,
        )
    }
}
